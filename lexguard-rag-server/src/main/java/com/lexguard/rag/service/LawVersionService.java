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
import com.lexguard.rag.config.RagAsyncConfig;
import com.lexguard.rag.mapper.LawDocMapper;
import com.lexguard.rag.mapper.LawParentMapper;
import com.lexguard.rag.model.LawChildChunk;
import com.lexguard.rag.model.LawParentChunk;
import com.lexguard.rag.model.LawPublishResult;
import com.lexguard.rag.model.LawSplitReport;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import javax.annotation.Nonnull;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/**
 * 法律知识库零空窗版本管理服务：
 * - 统一全异步文档摄取状态机：PARSING（HTTP 毫秒级受理）-> 后台隔离线程池全量解析/智能分类/父子切分 -> DRAFT / PARSE_FAILED；
 * - 启动自愈（@PostConstruct）：自动将进程异常重启残留的 PARSING 记录翻转为 PARSE_FAILED，杜绝僵尸任务；
 * - 发布时按 articleHash 增量 Diff（未变更条文直接复用旧向量，0 重算 Embedding）；
 * - 先写新版本 ACTIVE（refresh=true），紧接着软标旧版 DEPRECATED（expire_date=新版生效前一天）；
 * - 每日定时翻转到期法条状态，配合查询三重 Filter 实现双保险过期。
 */
@Slf4j
@Service
public class LawVersionService {

    /** 状态常量：已异步受理，正在后台线程池执行文档解析、分类与切片 */
    public static final String STATUS_PARSING = "PARSING";
    /** 状态常量：后台解析失败、正文为空、队列满拒收或服务重启中断 */
    public static final String STATUS_PARSE_FAILED = "PARSE_FAILED";
    /** 状态常量：解析切片完成，等待人工审校/编辑的草稿态（尚未入 ES） */
    public static final String STATUS_DRAFT = "DRAFT";
    /** 状态常量：已发布上线并同步 ES，参与现行有效法规检索 */
    public static final String STATUS_ACTIVE = "ACTIVE";
    /** 状态常量：已被新版替代或自然到期，软标废止退出检索 */
    public static final String STATUS_DEPRECATED = "DEPRECATED";

    /** 未进入 ES 索引的前置状态集合（删除时无需清理 ES，也无需强制确认） */
    private static final Set<String> NON_INDEXED_STATUSES = Set.of(STATUS_DRAFT, STATUS_PARSING, STATUS_PARSE_FAILED);
    /** 审计摘要列（audit_missing_nos）最大写入字符长度，防止超长异常消息撑爆字段 */
    private static final int MAX_AUDIT_MSG_LEN = 480;

    private final LawDocMapper lawDocMapper;
    private final LawParentMapper lawParentMapper;
    private final LawDocParser lawDocParser;
    private final LawDocTypeClassifier docTypeClassifier;
    private final LawParentChildSplitter splitter;
    private final BailianEmbeddingClient embeddingClient;
    private final ElasticsearchClient esClient;
    private final TransactionTemplate transactionTemplate;
    private final Executor lawParseExecutor;

    /**
     * 注入编程式 {@link TransactionTemplate} 与文档级独立线程池 {@code lawParseExecutor}，
     * 保证 PARSING 占位记录提交后再投递异步任务，并实现文档解析池与视觉单页池物理隔离。
     */
    public LawVersionService(LawDocMapper lawDocMapper,
                             LawParentMapper lawParentMapper,
                             LawDocParser lawDocParser,
                             LawDocTypeClassifier docTypeClassifier,
                             LawParentChildSplitter splitter,
                             BailianEmbeddingClient embeddingClient,
                             ElasticsearchClient esClient,
                             TransactionTemplate transactionTemplate,
                             @Qualifier(RagAsyncConfig.LAW_PARSE_EXECUTOR) Executor lawParseExecutor) {
        this.lawDocMapper = lawDocMapper;
        this.lawParentMapper = lawParentMapper;
        this.lawDocParser = lawDocParser;
        this.docTypeClassifier = docTypeClassifier;
        this.splitter = splitter;
        this.embeddingClient = embeddingClient;
        this.esClient = esClient;
        this.transactionTemplate = transactionTemplate;
        this.lawParseExecutor = lawParseExecutor;
    }

    /**
     * 服务启动自愈：将上次 JVM 异常退出或重启时卡在 PARSING 的记录翻转为 PARSE_FAILED，避免产生永久僵尸任务。
     */
    @PostConstruct
    public void recoverStaleParsingDocs() {
        try {
            int recovered = lawDocMapper.update(null, new LambdaUpdateWrapper<LawDocEntity>()
                    .eq(LawDocEntity::getStatus, STATUS_PARSING)
                    .set(LawDocEntity::getStatus, STATUS_PARSE_FAILED)
                    .set(LawDocEntity::getAuditMissingNos, "服务重启导致异步解析中断，请删除后重新上传"));
            if (recovered > 0) {
                log.warn("Recovered {} stale PARSING law doc(s) to PARSE_FAILED on startup.", recovered);
            }
        } catch (Exception e) {
            log.warn("Skipped startup PARSING recovery check: {}", e.getMessage());
        }
    }

    /**
     * 统一全异步上传受理入口（HTTP 约 20ms 返回，绝不阻塞 Tomcat 线程或触发 60s 网关超时）：
     * 1) 同步读取文件字节（Servlet InputStream 在请求结束后会失效，必须先读入内存再交后台线程）；
     * 2) 通过编程式 TransactionTemplate 先提交 PARSING 占位记录，严格确保提交完成后再投递线程池（消除 @Transactional + @Async 事务未提交竞态）；
     * 3) 后台由隔离线程池 lawParseExecutor 全量完成多格式解析、AI 路由、父子切分与落库，完成后翻转为 DRAFT 或 PARSE_FAILED。
     */
    public LawSplitReport submitAsyncUpload(String lawCode,
                                            String lawName,
                                            String version,
                                            String docType,
                                            LocalDate effectiveDate,
                                            LocalDate expireDate,
                                            String filename,
                                            InputStream inputStream) throws IOException {
        byte[] fileBytes = inputStream.readAllBytes();
        if (fileBytes.length == 0) {
            throw new BizException("上传的法律文档内容为空");
        }
        LocalDate eff = effectiveDate != null ? effectiveDate : LocalDate.now();
        LocalDate exp = expireDate != null ? expireDate : LocalDate.of(9999, 12, 31);
        String initialDocType = (docType == null || docType.isBlank())
                ? LawDocTypeClassifier.MODE_AUTO
                : docType.trim().toUpperCase(Locale.ROOT);

        // 先在独立事务内校验冲突并落库 PARSING 状态，确保后台线程查库时记录已提交可见
        LawDocEntity placeholder = transactionTemplate.execute(status -> {
            LawDocEntity existing = lawDocMapper.selectOne(new LambdaQueryWrapper<LawDocEntity>()
                    .eq(LawDocEntity::getLawCode, lawCode)
                    .eq(LawDocEntity::getVersion, version));
            if (existing != null) {
                if (STATUS_ACTIVE.equals(existing.getStatus())) {
                    throw new BizException("版本 " + lawCode + "@" + version + " 已生效，请升级新版本号后上传");
                }
                if (STATUS_DEPRECATED.equals(existing.getStatus())) {
                    throw new BizException("版本 " + lawCode + "@" + version + " 已归档废止，请使用新版本号或先确认强制删除旧版本");
                }
                if (STATUS_PARSING.equals(existing.getStatus())) {
                    throw new BizException("版本 " + lawCode + "@" + version + " 正在后台解析中，请稍候完成后再操作");
                }
                // 允许 DRAFT / PARSE_FAILED 同版本号直接覆盖重传：先清理旧草稿父条文与主记录
                lawParentMapper.delete(new LambdaQueryWrapper<LawParentEntity>()
                        .eq(LawParentEntity::getLawCode, lawCode)
                        .eq(LawParentEntity::getVersion, version));
                lawDocMapper.deleteById(existing.getId());
            }

            LawDocEntity doc = new LawDocEntity();
            doc.setLawCode(lawCode);
            doc.setLawName(lawName);
            doc.setVersion(version);
            doc.setDocType(initialDocType);
            doc.setStatus(STATUS_PARSING);
            doc.setEffectiveDate(eff);
            doc.setExpireDate(exp);
            doc.setArticleCount(0);
            doc.setAuditMissingNos("");
            doc.setCharLossRate(BigDecimal.ZERO);
            lawDocMapper.insert(doc);
            return doc;
        });

        if (placeholder == null || placeholder.getId() == null) {
            throw new BizException("创建异步解析任务记录失败");
        }
        Long docId = placeholder.getId();
        try {
            lawParseExecutor.execute(() -> executeAsyncParseAndSplit(
                    docId, lawCode, lawName, version, initialDocType, eff, exp, filename, fileBytes
            ));
        } catch (RejectedExecutionException rex) {
            markParseFailed(docId, "后台文档解析队列已满，请稍后重试");
            throw new BizException("后台文档解析队列繁忙，请稍后重试");
        }

        return LawSplitReport.builder()
                .docId(docId)
                .lawCode(lawCode)
                .lawName(lawName)
                .version(version)
                .docType(initialDocType)
                .status(STATUS_PARSING)
                .articleCount(0)
                .childCount(0)
                .missingArticleNos(List.of())
                .charLossRate(0.0)
                .parents(List.of())
                .children(List.of())
                .build();
    }

    /**
     * 后台文档全量解析流水线（运行在独立文档解析池 lawParseExecutor 内，视觉页并发运行在 visualPageExecutor 内，双池隔离防死锁）。
     */
    private void executeAsyncParseAndSplit(Long docId,
                                           String lawCode,
                                           String lawName,
                                           String version,
                                           String requestedDocType,
                                           LocalDate eff,
                                           LocalDate exp,
                                           String filename,
                                           byte[] fileBytes) {
        long startMs = System.currentTimeMillis();
        try {
            // 1. 全量多格式解析（不静默截断任何一页；记录所有重试后仍失败的视觉页位置）
            LawDocParser.ParseOutcome parseOutcome = lawDocParser.parseWithDiagnostics(
                    filename, new ByteArrayInputStream(fileBytes)
            );
            String cleanText = parseOutcome.cleanText();
            if (cleanText == null || cleanText.isBlank()) {
                markParseFailed(docId, "上传文档解析后正文为空（如为纯图扫描件，请确认视觉解析模型配置与网络正常）");
                return;
            }

            // 2. AUTO 模式下执行首中尾分层采样 + 全文结构指纹智能路由
            String effectiveDocType = requestedDocType;
            String classificationSource = LawDocTypeClassifier.SOURCE_MANUAL;
            if (LawDocTypeClassifier.MODE_AUTO.equalsIgnoreCase(requestedDocType)) {
                LawDocTypeClassifier.ClassificationResult cls = docTypeClassifier.classify(lawName, filename, cleanText);
                effectiveDocType = cls.docType();
                classificationSource = cls.source();
                log.info("Auto-classified law doc {}@{} ({}) -> {} [{}]: {}",
                        lawCode, version, filename, effectiveDocType, classificationSource, cls.reason());
            }

            // 3. 确定性多策略父子切片
            LawSplitReport report = splitter.split(
                    lawCode, lawName, version, effectiveDocType, eff.toString(), exp.toString(), cleanText
            );
            String auditSummary = composeAuditSummary(report.getMissingArticleNos(), parseOutcome.visualFailedLocations());

            // 4. 在独立写事务内落库父条文并将状态原子翻转为 DRAFT（二次校验记录未被中途删除）
            Boolean committed = transactionTemplate.execute(txStatus -> {
                LawDocEntity current = lawDocMapper.selectById(docId);
                if (current == null || !STATUS_PARSING.equals(current.getStatus())) {
                    return false;
                }
                lawParentMapper.delete(new LambdaQueryWrapper<LawParentEntity>()
                        .eq(LawParentEntity::getLawCode, lawCode)
                        .eq(LawParentEntity::getVersion, version));
                for (LawParentChunk p : report.getParents()) {
                    LawParentEntity entity = createEntity(eff, exp, p);
                    lawParentMapper.insert(entity);
                }
                current.setDocType(report.getDocType());
                current.setStatus(STATUS_DRAFT);
                current.setArticleCount(report.getArticleCount());
                current.setAuditMissingNos(auditSummary);
                current.setCharLossRate(BigDecimal.valueOf(report.getCharLossRate()));
                lawDocMapper.updateById(current);
                return true;
            });

            if (Boolean.TRUE.equals(committed)) {
                log.info("Async parsed law docId={} {}@{} -> DRAFT in {}ms (docType={}, cls={}, parents={}, children={}, visualPages={}, visualFailed={}, loss={}%)",
                        docId, lawCode, version, System.currentTimeMillis() - startMs,
                        report.getDocType(), classificationSource, report.getArticleCount(), report.getChildCount(),
                        parseOutcome.visualParsedCount(), parseOutcome.visualFailedLocations().size(), report.getCharLossRate());
            } else {
                log.warn("Async parse finished for docId={} {}@{}, but record was removed or changed state mid-flight.", docId, lawCode, version);
            }
        } catch (Throwable t) {
            log.error("Async parse failed for docId={} {}@{}: {}", docId, lawCode, version, t.getMessage(), t);
            String msg = t.getMessage() == null || t.getMessage().isBlank() ? t.getClass().getSimpleName() : t.getMessage();
            markParseFailed(docId, "后台解析失败：" + msg);
        }
    }

    /** 将切片器产出的父块模型转换为待落库的 MySQL {@code DRAFT} 父条文实体 */
    @Nonnull
    private static LawParentEntity createEntity(LocalDate eff, LocalDate exp, LawParentChunk p) {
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
        entity.setStatus(STATUS_DRAFT);
        entity.setEffectiveDate(eff);
        entity.setExpireDate(exp);
        entity.setFullText(p.getFullText());
        return entity;
    }

    /**
     * 以状态条件更新（CAS）将 {@code PARSING} 记录翻转为 {@code PARSE_FAILED} 并写入截断后的失败原因，
     * 避免并发删除或状态已前进时发生脏覆盖。
     */
    private void markParseFailed(Long docId, String reason) {
        try {
            // 仅允许从 PARSING 态流转为 PARSE_FAILED，防止延迟异常覆盖已变更状态
            lawDocMapper.update(null, new LambdaUpdateWrapper<LawDocEntity>()
                    .eq(LawDocEntity::getId, docId)
                    .eq(LawDocEntity::getStatus, STATUS_PARSING)
                    .set(LawDocEntity::getStatus, STATUS_PARSE_FAILED)
                    .set(LawDocEntity::getAuditMissingNos, truncateAuditText(reason)));
        } catch (Exception e) {
            log.error("Failed to mark docId={} as PARSE_FAILED: {}", docId, e.getMessage());
        }
    }

    /** 汇总切片漏条清单与视觉解析降级页清单，组装单列审计提示文本 */
    private String composeAuditSummary(List<String> missingArticleNos, List<String> visualFailedLocations) {
        List<String> parts = new ArrayList<>();
        if (missingArticleNos != null && !missingArticleNos.isEmpty()) {
            parts.add(String.join(",", missingArticleNos));
        }
        if (visualFailedLocations != null && !visualFailedLocations.isEmpty()) {
            parts.add("视觉解析降级页(" + String.join("、", visualFailedLocations) + "，请人工复核或重传)");
        }
        return truncateAuditText(String.join("；", parts));
    }

    /** 截断超长审计/错误摘要至 {@value #MAX_AUDIT_MSG_LEN} 字符以内，保障数据库字段安全写入 */
    private String truncateAuditText(String text) {
        if (text == null) {
            return "";
        }
        String trimmed = text.trim();
        return trimmed.length() <= MAX_AUDIT_MSG_LEN
                ? trimmed
                : trimmed.substring(0, MAX_AUDIT_MSG_LEN - 3) + "...";
    }

    /**
     * 将 {@code DRAFT} 草稿版本正式发布为现行有效（{@code ACTIVE}）版本，实现零空窗切换与增量向量复用：
     * <ol>
     *   <li>拉取同 {@code lawCode} 旧 {@code ACTIVE} 条文做 {@code articleHash} 增量 Diff：哈希一致直接复用 ES 旧子块及 1024 维向量（0 重算）；</li>
     *   <li>仅对新增或修订条文重新拆分子块并批量调用百炼 Embedding 向量化；</li>
     *   <li>先以 {@code DRAFT} 态写入 ES 父子索引（{@code refresh=false}），再批量切换为 {@code ACTIVE}（{@code refresh=true}），消除上线切换检索盲窗；</li>
     *   <li>将旧版本 ES 与 MySQL 记录软标记为 {@code DEPRECATED}，{@code expire_date} 自动置为新版生效前一日；</li>
     *   <li>最后同步更新 MySQL 新版主表与父条文表为 {@code ACTIVE} 并回填发布时间。</li>
     * </ol>
     *
     * @param docId 待发布草稿文档 ID
     * @return 发布统计结果（复用条文数、重算向量条文数、旧版废止文档数）
     */
    @Transactional(rollbackFor = Exception.class)
    public LawPublishResult publishVersion(Long docId) throws IOException {
        LawDocEntity draftDoc = lawDocMapper.selectById(docId);
        if (draftDoc == null) {
            throw new BizException(404, "未找到法律文档记录 docId=" + docId);
        }
        if (STATUS_ACTIVE.equals(draftDoc.getStatus())) {
            throw new BizException("该版本已处于 ACTIVE 生效状态");
        }
        if (STATUS_PARSING.equals(draftDoc.getStatus())) {
            throw new BizException("该文档仍在后台解析中，请等待进入 DRAFT 草稿态后再发布");
        }
        if (STATUS_PARSE_FAILED.equals(draftDoc.getStatus())) {
            throw new BizException("该文档解析失败，无法发布，请删除后重新上传");
        }
        if (!STATUS_DRAFT.equals(draftDoc.getStatus())) {
            throw new BizException("仅允许发布 DRAFT 草稿版本，当前状态为 " + draftDoc.getStatus());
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
                .eq(LawParentEntity::getStatus, STATUS_ACTIVE));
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
                                .status(STATUS_DRAFT)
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
                child.setStatus(STATUS_DRAFT);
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

        newEsParents.forEach(p -> p.setStatus(STATUS_ACTIVE));
        newEsChildren.forEach(c -> c.setStatus(STATUS_ACTIVE));
        bulkIndexParents(newEsParents, Refresh.True);
        bulkIndexChildren(newEsChildren, Refresh.True);

        // 4. 紧接着软标旧版本为 DEPRECATED（expire_date = 新版生效前一天）
        LocalDate oldExpire = draftDoc.getEffectiveDate().minusDays(1);
        int deprecatedCount = 0;
        if (!oldActiveParents.isEmpty()) {
            deprecatedCount = deprecateOldVersionsInEs(draftDoc.getLawCode(), draftDoc.getVersion(), oldExpire.toString());
            lawParentMapper.update(null, new LambdaUpdateWrapper<LawParentEntity>()
                    .eq(LawParentEntity::getLawCode, draftDoc.getLawCode())
                    .eq(LawParentEntity::getStatus, STATUS_ACTIVE)
                    .ne(LawParentEntity::getVersion, draftDoc.getVersion())
                    .set(LawParentEntity::getStatus, STATUS_DEPRECATED)
                    .set(LawParentEntity::getExpireDate, oldExpire));
            lawDocMapper.update(null, new LambdaUpdateWrapper<LawDocEntity>()
                    .eq(LawDocEntity::getLawCode, draftDoc.getLawCode())
                    .eq(LawDocEntity::getStatus, STATUS_ACTIVE)
                    .ne(LawDocEntity::getVersion, draftDoc.getVersion())
                    .set(LawDocEntity::getStatus, STATUS_DEPRECATED)
                    .set(LawDocEntity::getExpireDate, oldExpire));
        }

        // 5. MySQL 标记新版本 ACTIVE
        lawParentMapper.update(null, new LambdaUpdateWrapper<LawParentEntity>()
                .eq(LawParentEntity::getLawCode, draftDoc.getLawCode())
                .eq(LawParentEntity::getVersion, draftDoc.getVersion())
                .set(LawParentEntity::getStatus, STATUS_ACTIVE));
        draftDoc.setStatus(STATUS_ACTIVE);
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
                .status(STATUS_ACTIVE)
                .build();
    }

    /**
     * 每日凌晨定时扫描已过 expire_date 的现行法条，翻转状态为 DEPRECATED（双保险第一重）。
     */
    @Scheduled(cron = "0 10 0 * * ?")
    public void expireOutdatedLaws() {
        LocalDate today = LocalDate.now();
        List<LawDocEntity> expiredDocs = lawDocMapper.selectList(new LambdaQueryWrapper<LawDocEntity>()
                .eq(LawDocEntity::getStatus, STATUS_ACTIVE)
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
                doc.setStatus(STATUS_DEPRECATED);
                lawDocMapper.updateById(doc);
                lawParentMapper.update(null, new LambdaUpdateWrapper<LawParentEntity>()
                        .eq(LawParentEntity::getLawCode, doc.getLawCode())
                        .eq(LawParentEntity::getVersion, doc.getVersion())
                        .set(LawParentEntity::getStatus, STATUS_DEPRECATED));
                log.info("Expired outdated law doc {}@{}", doc.getLawCode(), doc.getVersion());
            } catch (Exception e) {
                log.error("Failed to expire law {}@{}: {}", doc.getLawCode(), doc.getVersion(), e.getMessage());
            }
        }
    }

    /** 查询全部法律文档版本记录（按创建时间倒序） */
    public List<LawDocEntity> listLawDocs() {
        return lawDocMapper.selectList(new LambdaQueryWrapper<LawDocEntity>()
                .orderByDesc(LawDocEntity::getCreateTime));
    }

    /** 按数值条号升序查询指定文档版本在 MySQL 中的全部父条文 */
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
        long activeDocs = docs.stream().filter(d -> STATUS_ACTIVE.equals(d.getStatus())).count();
        long draftDocs = docs.stream().filter(d -> STATUS_DRAFT.equals(d.getStatus())).count();
        long deprecatedDocs = docs.stream().filter(d -> STATUS_DEPRECATED.equals(d.getStatus())).count();
        long parsingDocs = docs.stream().filter(d -> STATUS_PARSING.equals(d.getStatus())).count();
        long failedDocs = docs.stream().filter(d -> STATUS_PARSE_FAILED.equals(d.getStatus())).count();

        long esParentTotal = countEsDocs(LexGuardConstants.ES_IDX_LAW_PARENT, null);
        long esParentActive = countEsDocs(LexGuardConstants.ES_IDX_LAW_PARENT, STATUS_ACTIVE);
        long esParentDeprecated = countEsDocs(LexGuardConstants.ES_IDX_LAW_PARENT, STATUS_DEPRECATED);
        long esChildTotal = countEsDocs(LexGuardConstants.ES_IDX_LAW_CHILD, null);
        long esChildActive = countEsDocs(LexGuardConstants.ES_IDX_LAW_CHILD, STATUS_ACTIVE);

        Map<String, Object> stats = new HashMap<>();
        stats.put("mysqlDocTotal", docs.size());
        stats.put("mysqlActiveDocs", activeDocs);
        stats.put("mysqlDraftDocs", draftDocs);
        stats.put("mysqlDeprecatedDocs", deprecatedDocs);
        stats.put("mysqlParsingDocs", parsingDocs);
        stats.put("mysqlFailedDocs", failedDocs);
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
            // 分支 A：更新草稿中已有父条文并重算正文 MD5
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
            // 分支 B：人工补录漏切条文（自动推导排序序号并按 {lawCode}_{version}_ART{seq} 生成 parentId）
            double seq = (articleSeq != null && articleSeq >= 0)
                    ? articleSeq
                    : LawParentChildSplitter.parseArticleNoLabel(cleanNo);
            if (seq < 0) {
                List<LawParentEntity> existing = previewParents(docId);
                seq = existing.isEmpty() ? 1.0 : existing.getLast().getArticleSeq() + 1.0;
            }
            String seqKey = (seq == Math.floor(seq))
                    ? String.valueOf((long) seq)
                    : BigDecimal.valueOf(seq).stripTrailingZeros().toPlainString().replace('.', '_');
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
            entity.setStatus(STATUS_DRAFT);
            entity.setEffectiveDate(doc.getEffectiveDate());
            entity.setExpireDate(doc.getExpireDate());
            entity.setFullText(cleanBody);
            lawParentMapper.insert(entity);
        }

        recomputeDraftAudit(doc);
        return inspectDocChunks(docId);
    }

    /**
     * 删除草稿态下的指定父条文，并立即重算该草稿版本的条文总数与漏条审计摘要。
     */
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
     * - DRAFT / PARSING / PARSE_FAILED 未入 ES 态：直接物理清理 MySQL 记录；
     * - ACTIVE / DEPRECATED 已发布/归档态：默认拦截防误删；显式传入 force=true 时同步清理 MySQL 与 ES 父子索引。
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> deleteLawVersion(Long docId, boolean force) throws IOException {
        LawDocEntity doc = lawDocMapper.selectById(docId);
        if (doc == null) {
            throw new BizException(404, "未找到法律文档 docId=" + docId);
        }
        boolean indexedInEs = !NON_INDEXED_STATUSES.contains(doc.getStatus());
        if (indexedInEs && !force) {
            throw new BizException("版本 " + doc.getLawCode() + "@" + doc.getVersion()
                    + " 处于 " + doc.getStatus() + " 状态，默认禁止直接删除；如需彻底清理 MySQL 与 ES 索引请确认强制删除");
        }

        long deletedEsDocs = 0L;
        if (indexedInEs) {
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

    /** 校验文档存在且处于 {@code DRAFT} 草稿态，否则阻断写操作以守卫已发布版本的不可变性 */
    private LawDocEntity requireDraftDoc(Long docId) {
        LawDocEntity doc = lawDocMapper.selectById(docId);
        if (doc == null) {
            throw new BizException(404, "未找到法律文档 docId=" + docId);
        }
        if (!STATUS_DRAFT.equals(doc.getStatus())) {
            throw new BizException("仅允许在 DRAFT 草稿态在线编辑/补录条文；已发布版本不可直接修改，请升级新版本");
        }
        return doc;
    }

    /**
     * 在草稿条文增删改后重算父条文数量与连续条号漏条审计结果（仅对成文法及含正式条号的司法解释启用漏条检查）。
     */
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
                parents.stream()
                        .filter(p -> LawParentChildSplitter.parseArticleNoLabel(p.getArticleNo()) > 0)
                        .map(LawParentEntity::getArticleSeq).toList())
                : List.of();
        doc.setArticleCount(parents.size());
        doc.setAuditMissingNos(truncateAuditText(String.join(",", missing)));
        lawDocMapper.updateById(doc);
    }

    /** 按子块 ID 后缀 {@code _C{n}} 的数值序号升序比较，避免字典序下 _C10 排在 _C2 之前 */
    private int compareChildId(String a, String b) {
        return Integer.compare(extractChildSeq(a), extractChildSeq(b));
    }

    /** 从 {@code {parentId}_C{n}} 中解析子块数值序号，格式异常时安全回退 0 */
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

    /** 按法规编码与版本号从 ES {@code lg_law_child} 批量拉取真实子块并按 {@code parentId} 分组，供切片透视接口使用 */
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

    /** 统计 ES 指定索引（可选按 {@code status} 过滤）的文档总数；ES 暂不可达时返回 0 */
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

    /** 按旧版 {@code parentId} 加载 ES 中已带有效向量的子块列表，用于增量发布时 0 成本复用旧向量 */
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

    /**
     * 通过 ES {@code updateByQuery} 将同 {@code lawCode} 下所有非新版本的旧 {@code ACTIVE} 父子文档批量软标为 {@code DEPRECATED}，
     * 并回写 {@code expire_date} 为新版生效前一日（立即 {@code refresh=true} 使旧版退出检索）。
     */
    private int deprecateOldVersionsInEs(String lawCode, String newVersion, String expireDateStr) throws IOException {
        var resp = esClient.updateByQuery(u -> u
                .index(LexGuardConstants.ES_IDX_LAW_PARENT, LexGuardConstants.ES_IDX_LAW_CHILD)
                .query(q -> q.bool(b -> b
                        .filter(f -> f.term(t -> t.field("law_code").value(lawCode)))
                        .filter(f -> f.term(t -> t.field("status").value(STATUS_ACTIVE)))
                        .mustNot(mn -> mn.term(t -> t.field("version").value(newVersion)))
                ))
                .script(s -> s
                        .source("ctx._source.status = 'DEPRECATED'; ctx._source.expire_date = params.exp;")
                        .params("exp", co.elastic.clients.json.JsonData.of(expireDateStr)))
                .refresh(true));
        return resp.updated() == null ? 0 : resp.updated().intValue();
    }

    /** 批量写入/覆盖 ES 父条文索引 {@code lg_law_parent}，存在任意失败项时抛出异常触发发布事务回滚 */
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

    /** 批量写入/覆盖 ES 子检索块索引 {@code lg_law_child}，存在任意失败项时抛出异常触发发布事务回滚 */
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

    /** 将 MySQL 父条文实体转换为 {@code DRAFT} 初始状态的 ES 父块模型（用于发布准备与草稿切片预览） */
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
                .status(STATUS_DRAFT)
                .effectiveDate(e.getEffectiveDate().toString())
                .expireDate(e.getExpireDate().toString())
                .fullText(e.getFullText())
                .build();
    }
}
