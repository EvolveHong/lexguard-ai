package com.lexguard.rag.service;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.Refresh;
import co.elastic.clients.elasticsearch.core.BulkRequest;
import co.elastic.clients.elasticsearch.core.BulkResponse;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.search.Hit;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.lexguard.common.api.BizException;
import com.lexguard.rag.entity.LawDocEntity;
import com.lexguard.rag.entity.LawParentEntity;
import com.lexguard.common.model.LexGuardConstants;
import com.lexguard.common.util.PiiMaskUtil;
import com.lexguard.rag.client.BailianEmbeddingClient;
import com.lexguard.rag.client.LawDocTypeClassifier;
import com.lexguard.rag.mapper.LawDocMapper;
import com.lexguard.rag.mapper.LawParentMapper;
import com.lexguard.rag.model.LawChildChunk;
import com.lexguard.rag.model.LawParentChunk;
import com.lexguard.rag.model.LawPublishResult;
import com.lexguard.rag.model.LawSplitReport;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 法律知识库零空窗版本管理服务：
 * - 上传切片落 DRAFT 供管理员预览审计（条号连续性 + 字符守恒）；
 * - 发布时按 articleHash 增量 Diff（未变更条文直接复用旧向量，0 重算 Embedding）；
 * - 先写新版本 ACTIVE（refresh=true），紧接着软标旧版 DEPRECATED（expire_date=新版生效前一天）；
 * - 每日定时翻转到期法条状态，配合查询三重 Filter 实现双保险过期。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LawVersionService {

    private final LawDocMapper lawDocMapper;
    private final LawParentMapper lawParentMapper;
    private final LawDocParser lawDocParser;
    private final LawDocTypeClassifier docTypeClassifier;
    private final LawParentChildSplitter splitter;
    private final BailianEmbeddingClient embeddingClient;
    private final ElasticsearchClient esClient;

    @Transactional(rollbackFor = Exception.class)
    public LawSplitReport uploadAndSplitDraft(String lawCode,
                                              String lawName,
                                              String version,
                                              String docType,
                                              LocalDate effectiveDate,
                                              LocalDate expireDate,
                                              String filename,
                                              InputStream inputStream) throws IOException {
        LocalDate eff = effectiveDate != null ? effectiveDate : LocalDate.now();
        LocalDate exp = expireDate != null ? expireDate : LocalDate.of(9999, 12, 31);

        String cleanText = lawDocParser.parseToCleanText(filename, inputStream);
        if (cleanText.isBlank()) {
            throw new BizException("上传的法律文档解析后正文为空");
        }

        String effectiveDocType = docType;
        String classificationSource = LawDocTypeClassifier.SOURCE_MANUAL;
        String classificationReason = "管理员手动指定文档类型";
        if (docType == null || docType.isBlank() || LawDocTypeClassifier.MODE_AUTO.equalsIgnoreCase(docType.trim())) {
            LawDocTypeClassifier.ClassificationResult cls = docTypeClassifier.classify(lawName, filename, cleanText);
            effectiveDocType = cls.docType();
            classificationSource = cls.source();
            classificationReason = cls.reason();
            log.info("Auto-classified law doc {}@{} ({}) -> {} [{}]: {}",
                    lawCode, version, filename, effectiveDocType, classificationSource, classificationReason);
        }

        LawSplitReport report = splitter.split(
                lawCode, lawName, version, effectiveDocType, eff.toString(), exp.toString(), cleanText
        );
        report.setClassificationSource(classificationSource);
        report.setClassificationReason(classificationReason);

        // 若同 lawCode + version 已有未发布草稿，覆盖重写
        LawDocEntity existing = lawDocMapper.selectOne(new LambdaQueryWrapper<LawDocEntity>()
                .eq(LawDocEntity::getLawCode, lawCode)
                .eq(LawDocEntity::getVersion, version));
        if (existing != null) {
            if ("ACTIVE".equals(existing.getStatus())) {
                throw new BizException("版本 " + lawCode + "@" + version + " 已生效，请升级新版本号后上传");
            }
            lawParentMapper.delete(new LambdaQueryWrapper<LawParentEntity>()
                    .eq(LawParentEntity::getLawCode, lawCode)
                    .eq(LawParentEntity::getVersion, version));
            lawDocMapper.deleteById(existing.getId());
        }

        LawDocEntity doc = new LawDocEntity();
        doc.setLawCode(lawCode);
        doc.setLawName(lawName);
        doc.setVersion(version);
        doc.setDocType(report.getDocType());
        doc.setStatus("DRAFT");
        doc.setEffectiveDate(eff);
        doc.setExpireDate(exp);
        doc.setArticleCount(report.getArticleCount());
        doc.setAuditMissingNos(String.join(",", report.getMissingArticleNos()));
        doc.setCharLossRate(BigDecimal.valueOf(report.getCharLossRate()));
        lawDocMapper.insert(doc);

        for (LawParentChunk p : report.getParents()) {
            LawParentEntity entity = new LawParentEntity();
            entity.setParentId(p.getParentId());
            entity.setLawCode(p.getLawCode());
            entity.setLawName(p.getLawName());
            entity.setVersion(p.getVersion());
            entity.setPartTitle(p.getPartTitle());
            entity.setChapterTitle(p.getChapterTitle());
            entity.setArticleNo(p.getArticleNo());
            entity.setArticleSeq(p.getArticleSeq());
            entity.setArticleHash(p.getArticleHash());
            entity.setStatus("DRAFT");
            entity.setEffectiveDate(eff);
            entity.setExpireDate(exp);
            entity.setFullText(p.getFullText());
            lawParentMapper.insert(entity);
        }

        report.setDocId(doc.getId());
        return report;
    }

    @Transactional(rollbackFor = Exception.class)
    public LawPublishResult publishVersion(Long docId) throws IOException {
        LawDocEntity draftDoc = lawDocMapper.selectById(docId);
        if (draftDoc == null) {
            throw new BizException(404, "未找到法律文档记录 docId=" + docId);
        }
        if ("ACTIVE".equals(draftDoc.getStatus())) {
            throw new BizException("该版本已处于 ACTIVE 生效状态");
        }

        List<LawParentEntity> draftParents = lawParentMapper.selectList(new LambdaQueryWrapper<LawParentEntity>()
                .eq(LawParentEntity::getLawCode, draftDoc.getLawCode())
                .eq(LawParentEntity::getVersion, draftDoc.getVersion())
                .orderByAsc(LawParentEntity::getArticleSeq));
        if (draftParents.isEmpty()) {
            throw new BizException("草稿中无有效父条文，无法发布");
        }

        // 1. 查询当前 ACTIVE 旧版本条文，做 articleHash 增量 Diff
        List<LawParentEntity> oldActiveParents = lawParentMapper.selectList(new LambdaQueryWrapper<LawParentEntity>()
                .eq(LawParentEntity::getLawCode, draftDoc.getLawCode())
                .eq(LawParentEntity::getStatus, "ACTIVE"));
        Map<String, LawParentEntity> oldByArticleNo = new HashMap<>();
        for (LawParentEntity old : oldActiveParents) {
            oldByArticleNo.put(old.getArticleNo(), old);
        }

        List<LawParentChunk> newEsParents = new ArrayList<>();
        List<LawChildChunk> newEsChildren = new ArrayList<>();
        List<LawChildChunk> childrenNeedEmbedding = new ArrayList<>();

        int reusedArticles = 0;
        int embeddedArticles = 0;

        for (LawParentEntity dp : draftParents) {
            LawParentChunk parentChunk = toDraftParentChunk(dp);
            newEsParents.add(parentChunk);

            LawParentEntity oldSame = oldByArticleNo.get(dp.getArticleNo());
            boolean hashMatched = oldSame != null && oldSame.getArticleHash().equals(dp.getArticleHash());

            if (hashMatched) {
                List<LawChildChunk> oldChildren = loadEsChildrenByParentId(oldSame.getParentId());
                if (!oldChildren.isEmpty()) {
                    int idx = 1;
                    for (LawChildChunk oc : oldChildren) {
                        newEsChildren.add(LawChildChunk.builder()
                                .childId(dp.getParentId() + "_C" + idx++)
                                .parentId(dp.getParentId())
                                .lawCode(dp.getLawCode())
                                .lawName(dp.getLawName())
                                .version(dp.getVersion())
                                .articleNo(dp.getArticleNo())
                                .status("DRAFT")
                                .effectiveDate(dp.getEffectiveDate().toString())
                                .expireDate(dp.getExpireDate().toString())
                                .text(oc.getText())
                                .embedding(oc.getEmbedding())
                                .build());
                    }
                    reusedArticles++;
                    continue;
                }
            }

            // 新增或修改条文：保留完整章节元数据直接拆子块并加入待 Embedding 列表
            List<LawChildChunk> splitChildren = splitter.splitParentToChildren(parentChunk);
            int idx = 1;
            for (LawChildChunk child : splitChildren) {
                child.setChildId(dp.getParentId() + "_C" + idx++);
                child.setParentId(dp.getParentId());
                child.setStatus("DRAFT");
                childrenNeedEmbedding.add(child);
                newEsChildren.add(child);
            }
            embeddedArticles++;
        }

        // 2. 批量向量化变更/新增子块（复用条文 0 API 调用）
        if (!childrenNeedEmbedding.isEmpty()) {
            List<String> texts = childrenNeedEmbedding.stream().map(LawChildChunk::getText).toList();
            List<List<Float>> vectors = embeddingClient.embedBatch(texts);
            for (int i = 0; i < childrenNeedEmbedding.size(); i++) {
                childrenNeedEmbedding.get(i).setEmbedding(vectors.get(i));
            }
        }

        // 3. 先落 ES 为 DRAFT，再批量切 ACTIVE（refresh=true），确保零空窗
        bulkIndexParents(newEsParents, Refresh.False);
        bulkIndexChildren(newEsChildren, Refresh.False);

        newEsParents.forEach(p -> p.setStatus("ACTIVE"));
        newEsChildren.forEach(c -> c.setStatus("ACTIVE"));
        bulkIndexParents(newEsParents, Refresh.True);
        bulkIndexChildren(newEsChildren, Refresh.True);

        // 4. 紧接着软标旧版本为 DEPRECATED（expire_date = 新版生效前一天）
        LocalDate oldExpire = draftDoc.getEffectiveDate().minusDays(1);
        int deprecatedCount = 0;
        if (!oldActiveParents.isEmpty()) {
            deprecatedCount = deprecateOldVersionsInEs(draftDoc.getLawCode(), draftDoc.getVersion(), oldExpire.toString());
            lawParentMapper.update(null, new LambdaUpdateWrapper<LawParentEntity>()
                    .eq(LawParentEntity::getLawCode, draftDoc.getLawCode())
                    .eq(LawParentEntity::getStatus, "ACTIVE")
                    .ne(LawParentEntity::getVersion, draftDoc.getVersion())
                    .set(LawParentEntity::getStatus, "DEPRECATED")
                    .set(LawParentEntity::getExpireDate, oldExpire));
            lawDocMapper.update(null, new LambdaUpdateWrapper<LawDocEntity>()
                    .eq(LawDocEntity::getLawCode, draftDoc.getLawCode())
                    .eq(LawDocEntity::getStatus, "ACTIVE")
                    .ne(LawDocEntity::getVersion, draftDoc.getVersion())
                    .set(LawDocEntity::getStatus, "DEPRECATED")
                    .set(LawDocEntity::getExpireDate, oldExpire));
        }

        // 5. MySQL 标记新版本 ACTIVE
        lawParentMapper.update(null, new LambdaUpdateWrapper<LawParentEntity>()
                .eq(LawParentEntity::getLawCode, draftDoc.getLawCode())
                .eq(LawParentEntity::getVersion, draftDoc.getVersion())
                .set(LawParentEntity::getStatus, "ACTIVE"));
        draftDoc.setStatus("ACTIVE");
        draftDoc.setPublishTime(LocalDateTime.now());
        lawDocMapper.updateById(draftDoc);

        log.info("Published law {}@{}: reused={}, embedded={}, deprecated={}",
                draftDoc.getLawCode(), draftDoc.getVersion(), reusedArticles, embeddedArticles, deprecatedCount);

        return LawPublishResult.builder()
                .docId(draftDoc.getId())
                .lawCode(draftDoc.getLawCode())
                .version(draftDoc.getVersion())
                .reusedArticleCount(reusedArticles)
                .embeddedArticleCount(embeddedArticles)
                .deprecatedArticleCount(deprecatedCount)
                .status("ACTIVE")
                .build();
    }

    /**
     * 每日凌晨定时扫描已过 expire_date 的现行法条，翻转状态为 DEPRECATED（双保险第一重）。
     */
    @Scheduled(cron = "0 10 0 * * ?")
    public void expireOutdatedLaws() {
        LocalDate today = LocalDate.now();
        List<LawDocEntity> expiredDocs = lawDocMapper.selectList(new LambdaQueryWrapper<LawDocEntity>()
                .eq(LawDocEntity::getStatus, "ACTIVE")
                .lt(LawDocEntity::getExpireDate, today));
        if (expiredDocs.isEmpty()) {
            return;
        }
        for (LawDocEntity doc : expiredDocs) {
            try {
                esClient.updateByQuery(u -> u
                        .index(LexGuardConstants.ES_IDX_LAW_PARENT, LexGuardConstants.ES_IDX_LAW_CHILD)
                        .query(q -> q.bool(b -> b
                                .filter(f -> f.term(t -> t.field("law_code").value(doc.getLawCode())))
                                .filter(f -> f.term(t -> t.field("version").value(doc.getVersion())))
                        ))
                        .script(s -> s.source("ctx._source.status = 'DEPRECATED'"))
                        .refresh(true));
                doc.setStatus("DEPRECATED");
                lawDocMapper.updateById(doc);
                lawParentMapper.update(null, new LambdaUpdateWrapper<LawParentEntity>()
                        .eq(LawParentEntity::getLawCode, doc.getLawCode())
                        .eq(LawParentEntity::getVersion, doc.getVersion())
                        .set(LawParentEntity::getStatus, "DEPRECATED"));
                log.info("Expired outdated law doc {}@{}", doc.getLawCode(), doc.getVersion());
            } catch (Exception e) {
                log.error("Failed to expire law {}@{}: {}", doc.getLawCode(), doc.getVersion(), e.getMessage());
            }
        }
    }

    public List<LawDocEntity> listLawDocs() {
        return lawDocMapper.selectList(new LambdaQueryWrapper<LawDocEntity>()
                .orderByDesc(LawDocEntity::getCreateTime));
    }

    public List<LawParentEntity> previewParents(Long docId) {
        LawDocEntity doc = lawDocMapper.selectById(docId);
        if (doc == null) {
            return List.of();
        }
        return lawParentMapper.selectList(new LambdaQueryWrapper<LawParentEntity>()
                .eq(LawParentEntity::getLawCode, doc.getLawCode())
                .eq(LawParentEntity::getVersion, doc.getVersion())
                .orderByAsc(LawParentEntity::getArticleSeq));
    }

    /**
     * 知识库全量父子切片与 ES 1024 维向量可视化明细：
     * - 已发布/已废止版本：直接从 ES lg_law_child 拉取真实子块与向量维度/前 6 维预览；
     * - 草稿版本（DRAFT）：实时运行切片器预览即将生成的子块与前缀注入效果（向量状态标为待发布）。
     */
    public Map<String, Object> inspectDocChunks(Long docId) {
        LawDocEntity doc = lawDocMapper.selectById(docId);
        if (doc == null) {
            throw new BizException(404, "未找到法律文档 docId=" + docId);
        }
        List<LawParentEntity> parents = previewParents(docId);
        Map<String, List<LawChildChunk>> esChildrenByParent = loadEsChildrenByVersion(doc.getLawCode(), doc.getVersion());

        List<Map<String, Object>> parentViews = new ArrayList<>();
        int totalChildren = 0;
        int totalVectorized = 0;

        for (LawParentEntity p : parents) {
            List<LawChildChunk> children = esChildrenByParent.get(p.getParentId());
            boolean fromEs = children != null && !children.isEmpty();
            if (!fromEs) {
                // DRAFT 态实时预览切分出的子块（完整保留章/节前缀、款项层级与冒号引导句注入）
                List<LawChildChunk> previewChildren = splitter.splitParentToChildren(toDraftParentChunk(p));
                int idx = 1;
                children = new ArrayList<>();
                for (LawChildChunk c : previewChildren) {
                    c.setChildId(p.getParentId() + "_C" + idx++);
                    c.setParentId(p.getParentId());
                    c.setStatus(p.getStatus());
                    children.add(c);
                }
            } else {
                children.sort((a, b) -> compareChildId(a.getChildId(), b.getChildId()));
            }

            List<Map<String, Object>> childViews = new ArrayList<>();
            for (LawChildChunk c : children) {
                List<Float> emb = c.getEmbedding();
                int dims = emb == null ? 0 : emb.size();
                if (dims > 0) {
                    totalVectorized++;
                }
                List<Float> previewVec = dims > 0 ? emb.subList(0, Math.min(6, dims)) : List.of();
                Map<String, Object> cv = new HashMap<>();
                cv.put("childId", c.getChildId());
                cv.put("status", c.getStatus());
                cv.put("text", c.getText());
                cv.put("charLength", c.getText() == null ? 0 : c.getText().length());
                cv.put("vectorDims", dims);
                cv.put("vectorPreview", previewVec);
                cv.put("inEs", fromEs);
                childViews.add(cv);
            }
            totalChildren += childViews.size();

            Map<String, Object> pv = new HashMap<>();
            pv.put("parentId", p.getParentId());
            pv.put("partTitle", p.getPartTitle());
            pv.put("chapterTitle", p.getChapterTitle());
            pv.put("articleNo", p.getArticleNo());
            pv.put("articleSeq", p.getArticleSeq());
            pv.put("articleHash", p.getArticleHash());
            pv.put("status", p.getStatus());
            pv.put("effectiveDate", p.getEffectiveDate().toString());
            pv.put("expireDate", p.getExpireDate().toString());
            pv.put("fullText", p.getFullText());
            pv.put("charLength", p.getFullText() == null ? 0 : p.getFullText().length());
            pv.put("inEs", fromEs);
            pv.put("children", childViews);
            parentViews.add(pv);
        }

        Map<String, Object> result = new HashMap<>();
        result.put("doc", doc);
        result.put("parentCount", parentViews.size());
        result.put("childCount", totalChildren);
        result.put("vectorizedChildCount", totalVectorized);
        result.put("parents", parentViews);
        return result;
    }

    /**
     * 汇总 MySQL + ES（lg_law_parent / lg_law_child）实时知识库存储概览。
     */
    public Map<String, Object> knowledgeStats() {
        List<LawDocEntity> docs = listLawDocs();
        long activeDocs = docs.stream().filter(d -> "ACTIVE".equals(d.getStatus())).count();
        long draftDocs = docs.stream().filter(d -> "DRAFT".equals(d.getStatus())).count();
        long deprecatedDocs = docs.stream().filter(d -> "DEPRECATED".equals(d.getStatus())).count();

        long esParentTotal = countEsDocs(LexGuardConstants.ES_IDX_LAW_PARENT, null);
        long esParentActive = countEsDocs(LexGuardConstants.ES_IDX_LAW_PARENT, "ACTIVE");
        long esParentDeprecated = countEsDocs(LexGuardConstants.ES_IDX_LAW_PARENT, "DEPRECATED");
        long esChildTotal = countEsDocs(LexGuardConstants.ES_IDX_LAW_CHILD, null);
        long esChildActive = countEsDocs(LexGuardConstants.ES_IDX_LAW_CHILD, "ACTIVE");

        Map<String, Object> stats = new HashMap<>();
        stats.put("mysqlDocTotal", docs.size());
        stats.put("mysqlActiveDocs", activeDocs);
        stats.put("mysqlDraftDocs", draftDocs);
        stats.put("mysqlDeprecatedDocs", deprecatedDocs);
        stats.put("esParentTotal", esParentTotal);
        stats.put("esParentActive", esParentActive);
        stats.put("esParentDeprecated", esParentDeprecated);
        stats.put("esChildTotal", esChildTotal);
        stats.put("esChildActive", esChildActive);
        return stats;
    }

    /**
     * 草稿态在线修正：编辑已有父条文或手动补录缺失条文，并自动重算 articleHash 与 auditMissingNos。
     * 严禁修改已发布 ACTIVE 或已废止 DEPRECATED 版本（不可变版本治理原则）。
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> saveOrUpdateDraftParent(Long docId,
                                                       String parentId,
                                                       String chapterTitle,
                                                       String articleNo,
                                                       Double articleSeq,
                                                       String fullText) {
        LawDocEntity doc = requireDraftDoc(docId);
        if (articleNo == null || articleNo.isBlank() || fullText == null || fullText.isBlank()) {
            throw new BizException("条号与条文正文均不能为空");
        }
        String cleanNo = articleNo.trim();
        String cleanBody = fullText.trim();
        if (parentId != null && !parentId.isBlank()) {
            LawParentEntity existing = lawParentMapper.selectById(parentId);
            if (existing == null || !doc.getLawCode().equals(existing.getLawCode())
                    || !doc.getVersion().equals(existing.getVersion())) {
                throw new BizException(404, "未找到草稿父条文 parentId=" + parentId);
            }
            double seq;
            if (articleSeq != null && articleSeq >= 0) {
                seq = articleSeq;
            } else {
                double parsed = LawParentChildSplitter.parseArticleNoLabel(cleanNo);
                seq = parsed > 0 ? parsed : existing.getArticleSeq();
            }
            existing.setChapterTitle(chapterTitle == null ? "" : chapterTitle.trim());
            existing.setArticleNo(cleanNo);
            existing.setArticleSeq(seq);
            existing.setFullText(cleanBody);
            existing.setArticleHash(PiiMaskUtil.md5Hex(cleanBody));
            lawParentMapper.updateById(existing);
        } else {
            double seq = (articleSeq != null && articleSeq >= 0)
                    ? articleSeq
                    : LawParentChildSplitter.parseArticleNoLabel(cleanNo);
            if (seq < 0) {
                List<LawParentEntity> existing = previewParents(docId);
                seq = existing.isEmpty() ? 1.0 : existing.getLast().getArticleSeq() + 1.0;
            }
            String seqKey = (seq == Math.floor(seq))
                    ? String.valueOf((int) seq)
                    : String.valueOf(seq).replace('.', '_');
            String newParentId = doc.getLawCode() + "_" + doc.getVersion() + "_ART" + seqKey;
            if (lawParentMapper.selectById(newParentId) != null) {
                throw new BizException("草稿中已存在同序号条文 " + newParentId + "，请直接编辑该条");
            }
            LawParentEntity entity = new LawParentEntity();
            entity.setParentId(newParentId);
            entity.setLawCode(doc.getLawCode());
            entity.setLawName(doc.getLawName());
            entity.setVersion(doc.getVersion());
            entity.setPartTitle("");
            entity.setChapterTitle(chapterTitle == null ? "" : chapterTitle.trim());
            entity.setArticleNo(cleanNo);
            entity.setArticleSeq(seq);
            entity.setArticleHash(PiiMaskUtil.md5Hex(cleanBody));
            entity.setStatus("DRAFT");
            entity.setEffectiveDate(doc.getEffectiveDate());
            entity.setExpireDate(doc.getExpireDate());
            entity.setFullText(cleanBody);
            lawParentMapper.insert(entity);
        }

        recomputeDraftAudit(doc);
        return inspectDocChunks(docId);
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> deleteDraftParent(Long docId, String parentId) {
        LawDocEntity doc = requireDraftDoc(docId);
        LawParentEntity existing = lawParentMapper.selectById(parentId);
        if (existing == null || !doc.getLawCode().equals(existing.getLawCode())
                || !doc.getVersion().equals(existing.getVersion())) {
            throw new BizException(404, "未找到草稿父条文 parentId=" + parentId);
        }
        lawParentMapper.deleteById(parentId);
        recomputeDraftAudit(doc);
        return inspectDocChunks(docId);
    }

    /**
     * 删除指定法律版本：
     * - DRAFT 草稿态：直接物理清理 MySQL 草稿主表与父条文；
     * - ACTIVE / DEPRECATED 已发布/归档态：默认拦截防误删；显式传入 force=true 时同步清理 MySQL 与 ES 父子索引。
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> deleteLawVersion(Long docId, boolean force) throws IOException {
        LawDocEntity doc = lawDocMapper.selectById(docId);
        if (doc == null) {
            throw new BizException(404, "未找到法律文档 docId=" + docId);
        }
        if (!"DRAFT".equals(doc.getStatus()) && !force) {
            throw new BizException("版本 " + doc.getLawCode() + "@" + doc.getVersion()
                    + " 处于 " + doc.getStatus() + " 状态，默认禁止直接删除；如需彻底清理 MySQL 与 ES 索引请确认强制删除");
        }

        long deletedEsDocs = 0L;
        if (!"DRAFT".equals(doc.getStatus())) {
            var esResp = esClient.deleteByQuery(d -> d
                    .index(LexGuardConstants.ES_IDX_LAW_PARENT, LexGuardConstants.ES_IDX_LAW_CHILD)
                    .query(q -> q.bool(b -> b
                            .filter(f -> f.term(t -> t.field("law_code").value(doc.getLawCode())))
                            .filter(f -> f.term(t -> t.field("version").value(doc.getVersion())))
                    ))
                    .refresh(true));
            deletedEsDocs = esResp.deleted() == null ? 0L : esResp.deleted();
        }

        int deletedMysqlParents = lawParentMapper.delete(new LambdaQueryWrapper<LawParentEntity>()
                .eq(LawParentEntity::getLawCode, doc.getLawCode())
                .eq(LawParentEntity::getVersion, doc.getVersion()));
        lawDocMapper.deleteById(docId);

        log.info("Deleted law version {}@{} (status={}, force={}): mysqlParents={}, esDocs={}",
                doc.getLawCode(), doc.getVersion(), doc.getStatus(), force, deletedMysqlParents, deletedEsDocs);

        Map<String, Object> result = new HashMap<>();
        result.put("docId", docId);
        result.put("lawCode", doc.getLawCode());
        result.put("version", doc.getVersion());
        result.put("deletedMysqlParents", deletedMysqlParents);
        result.put("deletedEsDocs", deletedEsDocs);
        return result;
    }

    private LawDocEntity requireDraftDoc(Long docId) {
        LawDocEntity doc = lawDocMapper.selectById(docId);
        if (doc == null) {
            throw new BizException(404, "未找到法律文档 docId=" + docId);
        }
        if (!"DRAFT".equals(doc.getStatus())) {
            throw new BizException("仅允许在 DRAFT 草稿态在线编辑/补录条文；已发布版本不可直接修改，请升级新版本");
        }
        return doc;
    }

    private void recomputeDraftAudit(LawDocEntity doc) {
        List<LawParentEntity> parents = lawParentMapper.selectList(new LambdaQueryWrapper<LawParentEntity>()
                .eq(LawParentEntity::getLawCode, doc.getLawCode())
                .eq(LawParentEntity::getVersion, doc.getVersion())
                .orderByAsc(LawParentEntity::getArticleSeq));
        boolean statuteAudit = LawParentChildSplitter.TYPE_STATUTE.equals(doc.getDocType())
                || (LawParentChildSplitter.TYPE_INTERPRETATION.equals(doc.getDocType())
                && parents.stream().anyMatch(p -> LawParentChildSplitter.parseArticleNoLabel(p.getArticleNo()) > 0));
        List<String> missing = statuteAudit
                ? LawParentChildSplitter.auditMissingArticleSeqs(
                parents.stream().map(LawParentEntity::getArticleSeq).toList())
                : List.of();
        doc.setArticleCount(parents.size());
        doc.setAuditMissingNos(String.join(",", missing));
        lawDocMapper.updateById(doc);
    }

    private int compareChildId(String a, String b) {
        return Integer.compare(extractChildSeq(a), extractChildSeq(b));
    }

    private int extractChildSeq(String childId) {
        if (childId == null) {
            return 0;
        }
        int idx = childId.lastIndexOf("_C");
        if (idx < 0) {
            return 0;
        }
        try {
            return Integer.parseInt(childId.substring(idx + 2));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private Map<String, List<LawChildChunk>> loadEsChildrenByVersion(String lawCode, String version) {
        Map<String, List<LawChildChunk>> grouped = new HashMap<>();
        try {
            SearchResponse<LawChildChunk> resp = esClient.search(s -> s
                            .index(LexGuardConstants.ES_IDX_LAW_CHILD)
                            .size(5000)
                            .query(q -> q.bool(b -> b
                                    .filter(f -> f.term(t -> t.field("law_code").value(lawCode)))
                                    .filter(f -> f.term(t -> t.field("version").value(version)))
                            )),
                    LawChildChunk.class);
            for (Hit<LawChildChunk> hit : resp.hits().hits()) {
                LawChildChunk c = hit.source();
                if (c != null && c.getParentId() != null) {
                    grouped.computeIfAbsent(c.getParentId(), k -> new ArrayList<>()).add(c);
                }
            }
        } catch (Exception e) {
            log.debug("Failed to load ES child chunks for {}@{}: {}", lawCode, version, e.getMessage());
        }
        return grouped;
    }

    private long countEsDocs(String index, String status) {
        try {
            var resp = esClient.count(c -> {
                c.index(index);
                if (status != null) {
                    c.query(q -> q.term(t -> t.field("status").value(status)));
                }
                return c;
            });
            return resp.count();
        } catch (Exception e) {
            return 0L;
        }
    }

    private List<LawChildChunk> loadEsChildrenByParentId(String parentId) throws IOException {
        SearchResponse<LawChildChunk> resp = esClient.search(s -> s
                        .index(LexGuardConstants.ES_IDX_LAW_CHILD)
                        .size(100)
                        .query(q -> q.term(t -> t.field("parent_id").value(parentId))),
                LawChildChunk.class);
        List<LawChildChunk> list = new ArrayList<>();
        for (Hit<LawChildChunk> hit : resp.hits().hits()) {
            if (hit.source() != null && hit.source().getEmbedding() != null && !hit.source().getEmbedding().isEmpty()) {
                list.add(hit.source());
            }
        }
        return list;
    }

    private int deprecateOldVersionsInEs(String lawCode, String newVersion, String expireDateStr) throws IOException {
        var resp = esClient.updateByQuery(u -> u
                .index(LexGuardConstants.ES_IDX_LAW_PARENT, LexGuardConstants.ES_IDX_LAW_CHILD)
                .query(q -> q.bool(b -> b
                        .filter(f -> f.term(t -> t.field("law_code").value(lawCode)))
                        .filter(f -> f.term(t -> t.field("status").value("ACTIVE")))
                        .mustNot(mn -> mn.term(t -> t.field("version").value(newVersion)))
                ))
                .script(s -> s
                        .source("ctx._source.status = 'DEPRECATED'; ctx._source.expire_date = params.exp;")
                        .params("exp", co.elastic.clients.json.JsonData.of(expireDateStr)))
                .refresh(true));
        return resp.updated() == null ? 0 : resp.updated().intValue();
    }

    private void bulkIndexParents(List<LawParentChunk> parents, Refresh refresh) throws IOException {
        BulkRequest.Builder br = new BulkRequest.Builder().refresh(refresh);
        for (LawParentChunk p : parents) {
            br.operations(op -> op.index(idx -> idx
                    .index(LexGuardConstants.ES_IDX_LAW_PARENT)
                    .id(p.getParentId())
                    .document(p)));
        }
        BulkResponse resp = esClient.bulk(br.build());
        if (resp.errors()) {
            throw new IOException("Bulk indexing lg_law_parent encountered errors");
        }
    }

    private void bulkIndexChildren(List<LawChildChunk> children, Refresh refresh) throws IOException {
        BulkRequest.Builder br = new BulkRequest.Builder().refresh(refresh);
        for (LawChildChunk c : children) {
            br.operations(op -> op.index(idx -> idx
                    .index(LexGuardConstants.ES_IDX_LAW_CHILD)
                    .id(c.getChildId())
                    .document(c)));
        }
        BulkResponse resp = esClient.bulk(br.build());
        if (resp.errors()) {
            throw new IOException("Bulk indexing lg_law_child encountered errors");
        }
    }

    private LawParentChunk toDraftParentChunk(LawParentEntity e) {
        return LawParentChunk.builder()
                .parentId(e.getParentId())
                .lawCode(e.getLawCode())
                .lawName(e.getLawName())
                .version(e.getVersion())
                .partTitle(e.getPartTitle())
                .chapterTitle(e.getChapterTitle())
                .articleNo(e.getArticleNo())
                .articleSeq(e.getArticleSeq())
                .articleHash(e.getArticleHash())
                .status("DRAFT")
                .effectiveDate(e.getEffectiveDate().toString())
                .expireDate(e.getExpireDate().toString())
                .fullText(e.getFullText())
                .build();
    }
}
