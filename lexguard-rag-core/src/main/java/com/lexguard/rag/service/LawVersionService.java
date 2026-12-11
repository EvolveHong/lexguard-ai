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
import com.lexguard.common.entity.LawDocEntity;
import com.lexguard.common.entity.LawParentEntity;
import com.lexguard.common.model.LexGuardConstants;
import com.lexguard.rag.client.BailianEmbeddingClient;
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

        LawSplitReport report = splitter.split(
                lawCode, lawName, version, docType, eff.toString(), exp.toString(), cleanText
        );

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

            // 新增或修改条文：切子块并加入待 Embedding 列表
            LawSplitReport singleSplit = splitter.split(
                    dp.getLawCode(), dp.getLawName(), dp.getVersion(), draftDoc.getDocType(),
                    dp.getEffectiveDate().toString(), dp.getExpireDate().toString(), dp.getFullText()
            );
            int idx = 1;
            for (LawChildChunk child : singleSplit.getChildren()) {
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
