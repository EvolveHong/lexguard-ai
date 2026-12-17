package com.lexguard.ai.service;

import com.lexguard.ai.client.BizInternalClient;
import com.lexguard.ai.model.AnalysisModels;
import com.lexguard.ai.service.pipeline.InquestContextLoader;
import com.lexguard.ai.service.pipeline.L1QualityCheckService;
import com.lexguard.ai.service.pipeline.L2DeepReasoningService;
import com.lexguard.ai.service.pipeline.L3AdvisoryReportService;
import com.lexguard.ai.service.pipeline.PrintComplianceService;
import com.lexguard.common.api.BizException;
import com.lexguard.common.dto.BizContractDtos;
import com.lexguard.common.model.InquestContext;
import com.lexguard.common.model.NoteQaVo;
import com.lexguard.common.util.NoteHtmlParser;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 4 层审讯分析流水线纯 DAG 编排器（核心 Workflow 引擎）。
 *
 * <p>架构定位：确定性任务编排与内部 RPC 调度（直调 8083 biz-server / 8084 rag-server，绝不绕 MCP）。
 *
 * <p>完整生命周期（外层治理 + 内层 4 层 DAG）：
 * <ol>
 *   <li><b>锁抢占与防抖合并</b>：经 {@link GpuQuotaDebounceService#submitWithDebounce} 抢占文档级分布式锁；若同笔录正在分析，则 CAS 写入防抖合并槽并通知前台 {@code QUEUED_MERGED}。</li>
 *   <li><b>GPU 信号量配额与定时续租</b>：按触发来源隔离抢占 Redisson 许可并启动 30s 定时续租（300s 封顶防泄露）。</li>
 *   <li><b>上下文拉取与增量门控</b>：解析笔录问答行、投影 ES {@code lg_note_qa} 并计算总字数与增量字数；自动保存全文不足 50 字直接短路跳过大模型。</li>
 *   <li><b>L0 规则直出（&lt;10ms，0 GPU）</b>：AC 自动机扫描 {@code STRICT} 红线错字即时推送 {@code QC_TYPO_RULE}，同时粗筛 {@code CONTEXTUAL} 语境规则。</li>
 *   <li><b>L1 实时质检并行扇出（W1/W2/W3）</b>：共享静态 {@code systemPrompt} 保 Prefix Cache，并行执行文本规范(W1)、六要素与事实卡提取(W2)、条件触发的涉法核查(W3)，汇聚后幂等落库并旁路异步重建 Neo4j 案件图谱。</li>
 *   <li><b>深度层门控与 L2 并行深度推理</b>：满足手动/完结触发或增量 &gt;= 50 字且事实卡未降级时，并行执行本篇/跨篇矛盾发现(L2-A)与行政案件智能量裁(L2-B)，矛盾项经三条件语义去重落库。</li>
 *   <li><b>L3 并行审讯辅助与 8 章综合报告</b>：并行生成针对性追问建议(L3-A)与手动/完结专属 8 章结构化报告(L3-B)，最终推送 {@code FINAL_SUCCESS}。</li>
 *   <li><b>防 Lost Wakeup 严格收尾</b>：内层 {@code finally} 关闭 SSE 流；外层 {@link GpuQuotaDebounceService} {@code finally} 严格按「停续租 → 放许可 → 锁内弹 pending → 解锁 → 锁外 Double-Check 弹 pending」顺序释放资源并自动续跑防抖槽中的最新草稿。</li>
 * </ol>
 */
@Slf4j
@Service
public class FourLayerOrchestrator {

    private final InquestContextLoader contextLoader;
    private final AcTypoEngine acTypoEngine;
    private final L1QualityCheckService l1Service;
    private final L2DeepReasoningService l2Service;
    private final L3AdvisoryReportService l3Service;
    private final PrintComplianceService printComplianceService;
    private final AnalysisResultStore resultStore;
    private final BizInternalClient bizClient;
    private final SseSessionManager sseSessionManager;
    private final GpuQuotaDebounceService quotaDebounceService;

    /** 外层异步流水线提交线程池（负责承载单份笔录完整编排与防抖续跑） */
    private final ExecutorService pipelineExecutor;
    /** 内层 DAG 扇出工作线程池（负责并行执行 W1/W2/W3、L2-A/B、L3-A/B 及旁路图谱重建） */
    private final ExecutorService dagWorkerExecutor;

    public FourLayerOrchestrator(InquestContextLoader contextLoader,
                                 AcTypoEngine acTypoEngine,
                                 L1QualityCheckService l1Service,
                                 L2DeepReasoningService l2Service,
                                 L3AdvisoryReportService l3Service,
                                 PrintComplianceService printComplianceService,
                                 AnalysisResultStore resultStore,
                                 BizInternalClient bizClient,
                                 SseSessionManager sseSessionManager,
                                 GpuQuotaDebounceService quotaDebounceService,
                                 @Qualifier("pipelineExecutor") ExecutorService pipelineExecutor,
                                 @Qualifier("dagWorkerExecutor") ExecutorService dagWorkerExecutor) {
        this.contextLoader = contextLoader;
        this.acTypoEngine = acTypoEngine;
        this.l1Service = l1Service;
        this.l2Service = l2Service;
        this.l3Service = l3Service;
        this.printComplianceService = printComplianceService;
        this.resultStore = resultStore;
        this.bizClient = bizClient;
        this.sseSessionManager = sseSessionManager;
        this.quotaDebounceService = quotaDebounceService;
        this.pipelineExecutor = pipelineExecutor;
        this.dagWorkerExecutor = dagWorkerExecutor;
    }

    /**
     * 异步触发单份审讯笔录的 4 层分析流水线。
     *
     * <p>调用方拿到返回的 {@code clientId} 后通过 SSE 订阅实时进度；实际执行被包装在
     * {@link GpuQuotaDebounceService#submitWithDebounce} 中，统一受文档锁防抖、GPU 信号量配额与 Lost Wakeup 保护。
     *
     * @param req 分析触发请求（含审讯 ID、触发类型、可选的编辑态草稿片段及 clientId）
     * @return 受理回执（包含 {@code clientId}、权威 {@code documentId}/{@code caseId} 与 {@code accepted}）
     */
    public Map<String, Object> triggerAsync(AnalysisModels.AnalyzeTriggerRequest req) {
        // 1. 同步拉取权威上下文（三标识、原文片段、适用六要素字典），确保入队前笔录存在且合法
        BizContractDtos.InquestContextResponse ctxResp = contextLoader.loadFullContext(req.getInquestId());
        InquestContext ctx = ctxResp.getContext();
        // 未传入 clientId 时自动签发唯一会话标识，供前端随后建立 EventSource 连接
        String clientId = (req.getClientId() == null || req.getClientId().isBlank())
                ? "SSE_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12)
                : req.getClientId();
        req.setClientId(clientId);

        // 先建 SSE 内存会话缓冲，避免异步线程抢先推送早期事件而浏览器尚未连上导致丢消息
        sseSessionManager.createSession(clientId);

        // triggerType: 1=自动保存增量触发，2=民警手动触发，3=审讯结束触发（>=2 视为高优手动/完结态）
        boolean manual = req.getTriggerType() >= 2;
        long reqTs = System.currentTimeMillis();
        try {
            // 2. 投递至外层流水线线程池，交由防抖与 GPU 配额服务统一管控锁抢占、合并槽、配额续租与自动续跑
            pipelineExecutor.execute(() -> quotaDebounceService.submitWithDebounce(
                    ctx.getDocumentId(),
                    manual,
                    reqTs,
                    req,
                    AnalysisModels.AnalyzeTriggerRequest.class,
                    r -> executePipelineInternal(r, ctxResp),
                    busyMsg -> {
                        // 抢锁失败说明同笔录正在分析，已合并入防抖槽：告知前端本次连接可关闭，等待在跑轮次续跑即可
                        sseSessionManager.emit(clientId, "QUEUED_MERGED", Map.of("message", busyMsg));
                        sseSessionManager.complete(clientId);
                    }
            ));
        } catch (Exception e) {
            // 线程池队列满触发拒绝策略时，先通知 SSE 通道再向上抛出 429 限流异常
            sseSessionManager.emit(clientId, "ERROR", Map.of("message", "当前审讯分析队列已满，请稍后再试"));
            sseSessionManager.complete(clientId);
            throw new BizException(429, "当前审讯分析并发已满，请稍后再试");
        }
        return Map.of(
                "clientId", clientId,
                "documentId", ctx.getDocumentId(),
                "caseId", ctx.getCaseId(),
                "accepted", true
        );
    }

    /**
     * 离线评测专用同步执行入口（供 {@link com.lexguard.ai.service.eval.OfflineEvalService} 跑黄金基准集）。
     *
     * <p>刻意绕过分布式锁、GPU 配额信号量、ES 落库与 SSE 推送，避免测试数据污染生产索引；
     * 依次同步串联 L0 AC 扫描 → L1-W1 文本规范 → L1-W2 六要素与事实卡 → L2-A 本篇矛盾检测。
     *
     * @param ctx          离线评测构造的虚拟审讯上下文
     * @param noteSegments 评测样本的笔录 HTML/文本片段列表
     * @return 聚合后的 {@code qcItems}、{@code elements} 与 {@code conflicts}
     */
    public Map<String, Object> runPipelineSyncForEval(InquestContext ctx, List<String> noteSegments) {
        List<NoteQaVo> lines = NoteHtmlParser.parseSegments(noteSegments);
        AcTypoEngine.ScanResult l0 = acTypoEngine.scan(lines, ctx);
        // 构建共享静态系统前缀，与线上保持一致的 Prompt 结构与 Prefix Cache 行为
        String systemPrompt = contextLoader.buildSharedSystemPrefix(ctx, lines);

        List<AnalysisModels.QcItem> qcItems = new ArrayList<>();
        for (AcTypoEngine.StrictHit hit : l0.strictHits()) {
            qcItems.add(l1Service.toStrictQcItem(hit));
        }
        qcItems.addAll(l1Service.runW1TextNorm(ctx, lines, systemPrompt, l0.contextualRules(), null));

        List<BizContractDtos.ElementDictDto> elementDict = contextLoader.loadApplicableElements(ctx);
        L1QualityCheckService.W2Output w2 = l1Service.runW2ElementsAndFact(ctx, lines, systemPrompt, elementDict, null);
        // 离线单篇评测暂不注入同案他方事实卡，聚焦单篇内部供述矛盾检出率
        List<AnalysisModels.ConflictItem> conflicts = l2Service.runL2Conflict(ctx, lines, systemPrompt, List.of(), null);

        return Map.of(
                "qcItems", qcItems,
                "elements", w2.elements(),
                "conflicts", conflicts
        );
    }

    /**
     * 打印/签字前合规门禁检查入口，委托 {@link PrintComplianceService} 执行确定性阻断校验与审计落库。
     */
    public Map<String, Object> printCheck(AnalysisModels.PrintCheckRequest req) {
        return printComplianceService.printCheck(req);
    }

    /**
     * 4 层审讯分析流水线核心执行体（在已持有文档级分布式锁与 GPU 配额租约的保护下运行）。
     *
     * <p>编排阶段依次为：笔录解析投影与字数门控 → L0 AC 规则直出 → L1(W1/W2/W3) 并行扇出与异步图谱重建
     * → 50 字增量/降级门控 → L2(矛盾/量裁) 并行深度推理 → L3(追问/8章报告) 并行辅助输出。
     */
    private void executePipelineInternal(AnalysisModels.AnalyzeTriggerRequest req,
                                         BizContractDtos.InquestContextResponse ctxResp) {
        InquestContext ctx = ctxResp.getContext();
        String clientId = req.getClientId();
        boolean manualOrFinish = req.getTriggerType() >= 2;
        try {
            // ==================== 阶段 0：原文解析、ES 投影与低字数短路门控 ====================
            // 优先取前端请求体中的最新编辑态草稿；未传时回退至 8083 已持久化的笔录片段
            List<String> rawSegments = (req.getNoteSegments() != null && !req.getNoteSegments().isEmpty())
                    ? req.getNoteSegments()
                    : ctxResp.getRawHtmlSegments();
            List<NoteQaVo> lines = NoteHtmlParser.parseSegments(rawSegments);
            if (lines.isEmpty()) {
                sseSessionManager.emit(clientId, "ERROR", Map.of("message", "笔录内容为空，无法分析"));
                return;
            }

            // 投影 ES lg_note_qa（归属 8083 biz-server 独占）并返回当前总字数与较上次分析的增量字数 deltaChars
            BizContractDtos.NoteProjectResponse proj = bizClient.projectNote(ctx, lines);
            int totalChars = proj.getTotalChars();
            int deltaChars = proj.getDeltaChars();
            sseSessionManager.emit(clientId, "NOTE_PARSED", Map.of(
                    "documentId", ctx.getDocumentId(),
                    "caseId", ctx.getCaseId(),
                    "totalChars", totalChars,
                    "deltaChars", deltaChars,
                    "lines", lines
            ));

            // 算力保护门控：自动保存且全文不足 50 字（笔录刚起头）时直接短路，避免无意义的大模型调用
            if (!manualOrFinish && totalChars < 50) {
                sseSessionManager.emit(clientId, "FINAL_SUCCESS", Map.of(
                        "skipped", true,
                        "reason", "自动保存全文不足 50 字，跳过大模型调用以节省算力"
                ));
                return;
            }

            // ==================== 阶段 1：L0 AC 自动机毫秒级规则直出（0 GPU） ====================
            long l0Start = System.currentTimeMillis();
            AcTypoEngine.ScanResult l0 = acTypoEngine.scan(lines, ctx);
            // STRICT 轨道：100% 确定性红线硬错字，直接封装为 QcItem 秒推前端标红
            List<AnalysisModels.QcItem> strictQcItems = l0.strictHits().stream()
                    .map(l1Service::toStrictQcItem)
                    .toList();
            sseSessionManager.emit(clientId, "QC_TYPO_RULE", Map.of(
                    "costMs", System.currentTimeMillis() - l0Start,
                    "strictItems", strictQcItems,
                    "triggeredContextRules", l0.contextualRules()
            ));

            // ==================== 阶段 2：L1 并行扇出（W1 文本规范 / W2 要素+事实卡 / W3 涉法核查） ====================
            // 构建全局共享的静态 systemPrompt（含案件背景+全篇带 [qaId] 笔录），后续所有 L1/L2/L3 节点共享以最大化 Prefix Cache 命中
            String sharedSystemPrefix = contextLoader.buildSharedSystemPrefix(ctx, lines);
            List<BizContractDtos.ElementDictDto> elementDict = ctxResp.getApplicableElements() == null
                    ? List.of() : ctxResp.getApplicableElements();
            // W3 涉法核查前置正则粗筛：仅当笔录出现“法/条/罪/拘留”等涉法词时才触发 RAG+LLM，否则零开销跳过
            boolean needLawCheck = l1Service.hasLawMention(lines);

            // W1：轻模型审查语境错词与笔录表述规范（30s 超时降级空列表，仅注入 L0 命中的少量 contextualRules 保前缀缓存）
            CompletableFuture<List<AnalysisModels.QcItem>> fW1 = CompletableFuture
                    .supplyAsync(() -> l1Service.runW1TextNorm(ctx, lines, sharedSystemPrefix, l0.contextualRules(), clientId), dagWorkerExecutor)
                    .orTimeout(30, TimeUnit.SECONDS)
                    .exceptionally(ex -> {
                        log.warn("L1-W1 degraded: {}", ex.getMessage());
                        return List.of();
                    });

            // W2：推理模型同步提取六要素覆盖矩阵与结构化事实卡 FactCard（65s 超时降级并标记 degraded=true）
            CompletableFuture<L1QualityCheckService.W2Output> fW2 = CompletableFuture
                    .supplyAsync(() -> l1Service.runW2ElementsAndFact(ctx, lines, sharedSystemPrefix, elementDict, clientId), dagWorkerExecutor)
                    .orTimeout(65, TimeUnit.SECONDS)
                    .exceptionally(ex -> {
                        log.warn("L1-W2 degraded: {}", ex.getMessage());
                        return new L1QualityCheckService.W2Output(List.of(), null, true);
                    });

            // W3：条件触发的涉法表述合规核查（检索 8084 Top-5 法条并反查核验 law_id 防编造，65s 超时降级空列表）
            CompletableFuture<List<AnalysisModels.QcItem>> fW3 = needLawCheck
                    ? CompletableFuture
                    .supplyAsync(() -> l1Service.runW3LawCheck(ctx, lines, sharedSystemPrefix, clientId), dagWorkerExecutor)
                    .orTimeout(65, TimeUnit.SECONDS)
                    .exceptionally(ex -> {
                        log.warn("L1-W3 degraded: {}", ex.getMessage());
                        return List.of();
                    })
                    : CompletableFuture.completedFuture(List.of());

            // Fan-in 汇聚：等待 L1 三路并行完成（各分支已自带超时与降级兜底，不会拖垮整体）
            CompletableFuture.allOf(fW1, fW2, fW3).join();

            // 合并 L0 红线错字 + W1 语境错词 + W3 涉法质检，执行指纹去重/滤忽略集/继承历史处置状态并落 ES
            List<AnalysisModels.QcItem> allQc = new ArrayList<>(strictQcItems);
            allQc.addAll(fW1.join());
            allQc.addAll(fW3.join());
            List<AnalysisModels.QcItem> persistedQc = resultStore.persistQcItemsIdempotent(ctx, allQc);

            L1QualityCheckService.W2Output w2 = fW2.join();
            boolean partialDegraded = w2.degraded();
            resultStore.persistElementsIdempotent(ctx, w2.elements());

            if (w2.factCard() != null) {
                // 事实卡双写落库（ES 持久 + Redis 2h Cache-Aside）
                resultStore.saveFactCard(w2.factCard());
                // 旁路异步推全案事实卡至 8083 biz-server 重建 Neo4j 案件关系图谱，不阻塞主分析链路
                List<AnalysisModels.FactCard> allCaseCards = resultStore.loadCaseFactCards(ctx.getCaseId());
                CompletableFuture.runAsync(() -> bizClient.triggerGraphRebuild(toGraphRebuildRequest(ctx, allCaseCards)), dagWorkerExecutor);
            }

            // 实时推送 L1 完整质检结果，让办案民警先看到错词、要素矩阵与事实卡，无需干等 L2/L3
            sseSessionManager.emit(clientId, "QC_DONE", Map.of(
                    "qcItems", persistedQc,
                    "elements", w2.elements(),
                    "factCard", w2.factCard() == null ? Map.of() : w2.factCard(),
                    "lawCheckTriggered", needLawCheck
            ));

            // ==================== 阶段 3：深度层增量门控与 L2 并行推理（矛盾发现 + 智能量裁） ====================
            // 自动保存需新增至少 50 字才触发高算力深度层；手动/完结强制放行。若 W2 事实卡降级为空，亦无法支撑 L2/L3 推理
            boolean runDeepLayers = manualOrFinish || deltaChars >= 50;
            if (!runDeepLayers || w2.factCard() == null) {
                sseSessionManager.emit(clientId, "FINAL_SUCCESS", Map.of(
                        "partialFlg", partialDegraded ? 1 : 0,
                        "deepLayerSkipped", true,
                        "reason", w2.factCard() == null ? "L1事实卡提取降级，跳过深度推理" : "增量不足 50 字，仅完成 L0+L1 实时质检"
                ));
                return;
            }

            // 拉取同案其他笔录的事实卡（排除当前文档自身），作为跨笔录供述比对与追问上下文
            List<AnalysisModels.FactCard> siblingCards = resultStore.loadCaseFactCards(ctx.getCaseId()).stream()
                    .filter(fc -> !ctx.getDocumentId().equals(fc.getDocumentId()))
                    .toList();

            // 筛选出尚未覆盖的要素（coverStatus == 0），传入 L2-B 量裁提示与 L3-A 追问生成
            List<AnalysisModels.ElementCheckItem> missingElements = w2.elements().stream()
                    .filter(e -> e.getCoverStatus() == 0)
                    .toList();

            // L2-A：开启思考模式排查本笔录内部前后矛盾及跨同案笔录供述冲突（120s 超时降级）
            CompletableFuture<List<AnalysisModels.ConflictItem>> fConflict = CompletableFuture
                    .supplyAsync(() -> l2Service.runL2Conflict(ctx, lines, sharedSystemPrefix, siblingCards, clientId), dagWorkerExecutor)
                    .orTimeout(120, TimeUnit.SECONDS)
                    .exceptionally(ex -> {
                        log.warn("L2-A Conflict degraded: {}", ex.getMessage());
                        return List.of();
                    });

            // L2-B：智能量裁（内部含手动/行政嫌疑人/R01~R04 四要素硬短路门禁，90s 超时降级）
            CompletableFuture<AnalysisModels.SentencingResult> fSentencing = CompletableFuture
                    .supplyAsync(() -> l2Service.runL2Sentencing(ctx, sharedSystemPrefix, manualOrFinish, w2.elements(), missingElements, clientId), dagWorkerExecutor)
                    .orTimeout(90, TimeUnit.SECONDS)
                    .exceptionally(ex -> {
                        log.warn("L2-B Sentencing degraded: {}", ex.getMessage());
                        return AnalysisModels.SentencingResult.builder()
                                .skipped(true).skipReason("量裁模型调用超时降级").build();
                    });

            CompletableFuture.allOf(fConflict, fSentencing).join();
            // 矛盾项经「同 subType + qaId 锚点交集 + 语义余弦 >= 0.80」三条件去重并继承历史处置状态后落 ES
            List<AnalysisModels.ConflictItem> conflicts = resultStore.persistConflictsWithDedup(ctx, fConflict.join());
            AnalysisModels.SentencingResult sentencing = fSentencing.join();

            sseSessionManager.emit(clientId, "L2_DONE", Map.of(
                    "conflicts", conflicts,
                    "sentencing", sentencing
            ));

            // ==================== 阶段 4：L3 并行审讯辅助（追问建议 + 8 章综合分析报告） ====================
            // L3-A：基于缺失要素、检出矛盾与同案事实卡生成针对性下一轮追问建议（65s 超时降级）
            CompletableFuture<List<AnalysisModels.SuggestionItem>> fSuggestion = CompletableFuture
                    .supplyAsync(() -> l3Service.runL3Suggestion(ctx, sharedSystemPrefix, missingElements, conflicts, siblingCards, clientId), dagWorkerExecutor)
                    .orTimeout(65, TimeUnit.SECONDS)
                    .exceptionally(ex -> {
                        log.warn("L3-A Suggestion degraded: {}", ex.getMessage());
                        return List.of();
                    });

            // L3-B：8 章综合分析报告仅在手动分析或结束审讯时生成（自动保存直接跳过以控算力，90s 超时降级）
            CompletableFuture<AnalysisModels.AnalysisReportResult> fReport = manualOrFinish
                    ? CompletableFuture
                    .supplyAsync(() -> l3Service.runL3Report(ctx, sharedSystemPrefix, w2, conflicts, sentencing, clientId), dagWorkerExecutor)
                    .orTimeout(90, TimeUnit.SECONDS)
                    .exceptionally(ex -> {
                        log.warn("L3-B Report degraded: {}", ex.getMessage());
                        return AnalysisModels.AnalysisReportResult.builder().skipped(true).build();
                    })
                    : CompletableFuture.completedFuture(AnalysisModels.AnalysisReportResult.builder().skipped(true).build());

            CompletableFuture.allOf(fSuggestion, fReport).join();

            // 推送终态事件，前端完成全量渲染并停止进度指示
            sseSessionManager.emit(clientId, "FINAL_SUCCESS", Map.of(
                    "partialFlg", partialDegraded ? 1 : 0,
                    "suggestions", fSuggestion.join(),
                    "report", fReport.join()
            ));
        } catch (Exception e) {
            log.error("Pipeline execution error for clientId={}", clientId, e);
            sseSessionManager.emit(clientId, "ERROR", Map.of("message", e.getMessage()));
        } finally {
            // 无论正常完成还是异常中断，必须显式完结 SSE 会话；外层锁/配额/防抖续跑由 GpuQuotaDebounceService.finally 严格接管
            sseSessionManager.complete(clientId);
        }
    }

    /**
     * 将 AI 侧全案 {@link AnalysisModels.FactCard} 列表转换为 8083 biz-server 约定的 Neo4j 图谱重建请求 DTO。
     */
    private BizContractDtos.GraphRebuildRequest toGraphRebuildRequest(InquestContext ctx, List<AnalysisModels.FactCard> cards) {
        List<BizContractDtos.GraphFactCardDto> dtoCards = cards.stream().map(fc ->
                BizContractDtos.GraphFactCardDto.builder()
                        .documentId(fc.getDocumentId())
                        .caseId(fc.getCaseId())
                        .personId(fc.getPersonId())
                        .personName(fc.getPersonName())
                        .personIdNo(fc.getPersonIdNo())
                        .personRole(fc.getPersonRole())
                        .entities(fc.getEntities() == null ? List.of() : fc.getEntities().stream().map(e ->
                                BizContractDtos.GraphEntityDto.builder()
                                        .name(e.getName()).type(e.getType()).role(e.getRole()).idNo(e.getIdNo())
                                        .build()).toList())
                        .relations(fc.getRelations() == null ? List.of() : fc.getRelations().stream().map(r ->
                                BizContractDtos.GraphRelationDto.builder()
                                        .from(r.getFrom()).to(r.getTo()).relType(r.getRelType())
                                        .confidence(r.getConfidence()).qaId(r.getQaId()).quote(r.getQuote())
                                        .build()).toList())
                        .build()
        ).toList();
        return BizContractDtos.GraphRebuildRequest.builder()
                .context(ctx)
                .factCards(dtoCards)
                .build();
    }
}
