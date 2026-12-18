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
import com.lexguard.common.event.InquestSavedEvent;
import com.lexguard.common.model.InquestContext;
import com.lexguard.common.model.NoteQaVo;
import com.lexguard.common.security.PoliceContextHolder;
import com.lexguard.common.security.PolicePrincipal;
import com.lexguard.common.util.NoteHtmlParser;
import com.lexguard.common.util.PiiMaskUtil;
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
 * <p>架构定位：确定性任务编排与内部 RPC 调度（直调 {@code biz-server} / {@code rag-server}，绝不绕 MCP）。
 *
 * <p><b>本编排器的触发入口</b>：
 * <ul>
 *   <li><b>事件驱动（保存笔录后触发）</b>：{@link #handleInquestSavedEvent}，由 {@code InquestSavedEventConsumer} 消费 {@code biz-server} 投递的
 *       Redis Stream {@code lg:stream:inquest:saved} 后调用；</li>
 *   <li><b>HTTP 直触（仅重新分析）</b>：{@link #triggerAsync}，由 {@code NoteAnalyzeController#trigger}（{@code POST /api/analyze/trigger}）调用，不经消息流；</li>
 *   <li><b>离线评测（同步）</b>：{@link #runPipelineSyncForEval}，由 {@code OfflineEvalService} 调用。</li>
 * </ul>
 *
 * <p>完整生命周期（外层治理 + 内层 4 层 DAG）：
 * <ol>
 *   <li><b>锁抢占与防抖合并</b>：经 {@link GpuQuotaDebounceService#submitWithDebounce} 抢占文档级分布式锁；若同笔录正在分析，则 CAS 写入防抖合并槽并通知前台 {@code QUEUED_MERGED}。</li>
 *   <li><b>GPU 信号量配额与定时续租</b>：按触发来源隔离抢占 Redisson 许可并启动 30s 定时续租（300s 封顶防泄露）。</li>
 *   <li><b>上下文拉取与增量门控</b>：实时拉取 {@code biz-server} 已落盘权威正文与权威计算的 {@code totalChars / deltaChars}；自动保存全文不足 50 字直接短路跳过大模型。</li>
 *   <li><b>L0 规则直出（&lt;10ms，0 GPU）</b>：AC 自动机扫描 {@code STRICT} 红线错字即时推送 {@code QC_TYPO_RULE}，同时粗筛 {@code CONTEXTUAL} 语境规则。</li>
 *   <li><b>L1 实时质检并行扇出（W1/W2/W3）+ OCC 乐观并发对账</b>：共享静态 {@code systemPrompt} 保 Prefix Cache，并行执行文本规范(W1)、六要素与事实卡提取(W2)、条件触发的涉法核查(W3)；汇聚后提交前实时复读权威正文比对 {@code noteHash} 对账防过期告警回弹，再幂等落库并旁路异步重建 Neo4j 案件图谱。</li>
 *   <li><b>深度层门控与 L2 并行深度推理</b>：满足手动/完结触发或增量 &gt;= 50 字且事实卡未降级时，并行执行本篇(A/B双侧定位)/跨篇矛盾发现(L2-A)与行政案件智能量裁+3级法条反查(L2-B)，矛盾项经三条件语义去重落库。</li>
 *   <li><b>L3 并行审讯辅助与 8 章综合报告</b>：并行生成针对性追问建议(L3-A)与手动/完结专属 8 章结构化报告(L3-B)，最终推送 {@code FINAL_SUCCESS}。</li>
 *   <li><b>防 Lost Wakeup 严格收尾</b>：内层 {@code finally} 复位常驻频道运行态（一次性会话则关闭）；外层 {@link GpuQuotaDebounceService} {@code finally} 严格按「停续租 → 放许可 → 锁内弹 pending → 解锁 → 锁外 Double-Check 弹 pending」顺序释放资源并自动续跑防抖槽中的最新草稿。</li>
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
     * 事件驱动入口：处理「笔录已保存」事件（由 {@code InquestSavedEventConsumer} 从 Redis Stream 拉取后调用）。
     * <ul>
     *   <li>异步投递到 {@code pipelineExecutor}，经「文档锁 + 防抖合并槽 + GPU 配额」后执行 {@link #executePipelineInternal}；</li>
     *   <li>分析结果推送到该场审讯的常驻 SSE 频道 {@code INQ:{inquestId}}（或事件携带的显式 {@code clientId}）；</li>
     *   <li>执行完毕或安全合入 Redis {@code lg:pending} 防抖槽后回调 {@code onAcknowledged} 确认 Stream ACK；</li>
     *   <li>线程池饱和拒绝时不确认 ACK，事件留在 Pending 队列等待自动重认领。</li>
     * </ul>
     */
    public void handleInquestSavedEvent(InquestSavedEvent event, Runnable onAcknowledged) {
        // 事件不完整（缺审讯 ID 或文书 ID）无法分析，直接确认丢弃，避免毒丸消息反复重试
        if (event == null || event.getInquestId() == null || event.getInquestId().isBlank()
                || event.getDocumentId() == null || event.getDocumentId().isBlank()) {
            if (onAcknowledged != null) {
                onAcknowledged.run();
            }
            return;
        }
        // 确定结果推送的 SSE 频道：优先用事件显式指定的 clientId，否则推给这场审讯的常驻频道
        String channelKey = (event.getClientId() != null && !event.getClientId().isBlank())
                ? event.getClientId()
                : SseSessionManager.inquestChannelKey(event.getInquestId());

        // 把事件转成分析请求：字数、增量字数直接沿用 biz-server 计算的权威值
        AnalysisModels.AnalyzeTriggerRequest req = AnalysisModels.AnalyzeTriggerRequest.builder()
                .inquestId(event.getInquestId())
                .triggerType(event.getTriggerType())
                .clientId(channelKey)
                .eventId(event.getEventId())
                .triggerSource("EVENT_STREAM")
                .totalChars(event.getTotalChars())
                .deltaChars(event.getDeltaChars())
                .build();

        // 以保存时间戳作为版本号，防抖槽按时间序只保留最新一版
        long reqTs = event.getSaveTimestamp() > 0 ? event.getSaveTimestamp() : System.currentTimeMillis();
        try {
            // 交给线程池异步执行，立即返回，不阻塞消费线程继续拉取下一条消息
            pipelineExecutor.execute(() -> {
                boolean shouldAck = true;
                try {
                    // 抢文档锁和 GPU 配额后跑流水线（含续跑时动态判定触发类型）；同一笔录已在分析则把请求合并进防抖槽
                    quotaDebounceService.submitWithDebounce(
                            event.getDocumentId(),
                            r -> r.getTriggerType() >= 2,
                            reqTs,
                            req,
                            AnalysisModels.AnalyzeTriggerRequest.class,
                            this::executePipelineInternal,
                            busyMsg -> sseSessionManager.emit(channelKey, "QUEUED_MERGED", Map.of(
                                    "message", busyMsg,
                                    "eventId", event.getEventId() == null ? "" : event.getEventId()
                            ))
                    );
                } catch (BizException be) {
                    // GPU 配额已满（429）等瞬时限流：不确认 ACK，让事件留在 Pending 队列待配额空闲后自动重认领
                    shouldAck = (be.getCode() != 429);
                    log.warn("Event pipeline rejected for eventId={} inquestId={} (code={}, ack={}): {}",
                            event.getEventId(), event.getInquestId(), be.getCode(), shouldAck, be.getMessage());
                    sseSessionManager.emit(channelKey, "ERROR", Map.of("message", be.getMessage()));
                    sseSessionManager.complete(channelKey);
                } catch (Exception ex) {
                    // 锁/配额基础设施等意外异常：同样不确认 ACK，保留在 Pending 队列等待重认领
                    shouldAck = false;
                    log.error("Unexpected error before pipeline execution for eventId={} inquestId={}: {}",
                            event.getEventId(), event.getInquestId(), ex.getMessage(), ex);
                    sseSessionManager.emit(channelKey, "ERROR", Map.of("message", "审讯分析调度异常，系统稍后将自动重试"));
                    sseSessionManager.complete(channelKey);
                } finally {
                    // 仅当正常执行完成或安全合入 Redis lg:pending 防抖槽时才确认 XACK
                    if (shouldAck && onAcknowledged != null) {
                        onAcknowledged.run();
                    }
                }
            });
        } catch (Exception e) {
            log.warn("Pipeline executor rejected InquestSavedEvent eventId={} inquestId={}, leaving unacked for PEL retry: {}",
                    event.getEventId(), event.getInquestId(), e.getMessage());
            sseSessionManager.emit(channelKey, "ERROR", Map.of("message", "当前审讯分析队列已满，事件将在空闲后自动重试"));
        }
    }

    /**
     * HTTP 直触入口：手动异步触发单份审讯笔录的 4 层重新分析（不经消息流，不修改 MySQL 正文，直接读取 {@code biz-server} 已落盘权威笔录）。
     *
     * <p>由 {@code NoteAnalyzeController#trigger}（前端「仅重新分析」按钮）调用，后续执行体与事件驱动入口相同（{@link #executePipelineInternal}）。
     *
     * @param req 分析触发请求（含审讯 ID、触发类型及可选 clientId）
     * @return 受理回执（包含 {@code clientId}、权威 {@code documentId}/{@code caseId} 与 {@code accepted}）
     */
    public Map<String, Object> triggerAsync(AnalysisModels.AnalyzeTriggerRequest req) {
        // 1. 同步拉取权威上下文校验审讯合法性与当前登录民警 ABAC 权限；实际执行体内会再次刷新拉取最新落盘正文防防抖续跑读旧数据
        BizContractDtos.InquestContextResponse ctxResp = contextLoader.loadFullContext(req.getInquestId());
        InquestContext ctx = ctxResp.getContext();
        enforceCaseAccess(ctx, "触发分析");
        String clientId = (req.getClientId() == null || req.getClientId().isBlank())
                ? SseSessionManager.inquestChannelKey(req.getInquestId())
                : req.getClientId();
        req.setClientId(clientId);
        if (req.getTriggerSource() == null || req.getTriggerSource().isBlank()) {
            req.setTriggerSource("MANUAL");
        }

        // 仅非持久化一次性会话才需重置会话缓冲；常驻频道保持原缓冲并靠 ANALYSIS_STARTED 界定新轮次
        if (!SseSessionManager.isPersistentChannel(clientId)) {
            sseSessionManager.createSession(clientId);
        }

        long reqTs = System.currentTimeMillis();
        try {
            pipelineExecutor.execute(() -> {
                try {
                    quotaDebounceService.submitWithDebounce(
                            ctx.getDocumentId(),
                            r -> r.getTriggerType() >= 2,
                            reqTs,
                            req,
                            AnalysisModels.AnalyzeTriggerRequest.class,
                            this::executePipelineInternal,
                            busyMsg -> {
                                sseSessionManager.emit(clientId, "QUEUED_MERGED", Map.of("message", busyMsg));
                                sseSessionManager.complete(clientId);
                            }
                    );
                } catch (Exception ex) {
                    // 异步线程内发生 GPU 限流（429）或调度异常时，显式推送 ERROR 并完结会话，防止前端一直转圈
                    log.warn("Manual pipeline submission failed for clientId={} docId={}: {}",
                            clientId, ctx.getDocumentId(), ex.getMessage());
                    sseSessionManager.emit(clientId, "ERROR", Map.of(
                            "message", ex.getMessage() == null ? "审讯分析触发失败，请稍后重试" : ex.getMessage()
                    ));
                    sseSessionManager.complete(clientId);
                }
            });
        } catch (Exception e) {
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
     * 读取指定审讯笔录最近一次持久化在 ES 中的分析快照（带实时 ABAC 权限校验，并与 MySQL 当前权威正文对账，
     * 确保刷新/切换页面后绝不回显已被采纳替换或手动改掉的过期质检告警）。
     */
    public Map<String, Object> loadLatestAnalysis(String inquestId) {
        BizContractDtos.InquestContextResponse ctxResp = contextLoader.loadFullContext(inquestId);
        InquestContext ctx = ctxResp.getContext();
        enforceCaseAccess(ctx, "查看分析结果");
        List<NoteQaVo> latestLines = NoteHtmlParser.parseSegments(ctxResp.getRawHtmlSegments());
        return resultStore.loadLatestAnalysisSnapshot(ctx.getDocumentId(), latestLines);
    }

    /**
     * 打印/签字前合规门禁检查入口，委托 {@link PrintComplianceService} 执行确定性阻断校验与审计落库。
     */
    public Map<String, Object> printCheck(AnalysisModels.PrintCheckRequest req) {
        return printComplianceService.printCheck(req);
    }

    /** 统一校验当前登录民警对目标案件的 ABAC 访问权限（与业务中台规则保持严格一致） */
    private void enforceCaseAccess(InquestContext ctx, String action) {
        PolicePrincipal principal = PoliceContextHolder.getPrincipal();
        if (principal == null) {
            throw new BizException(401, "未携带有效民警身份令牌，拒绝" + action);
        }
        if (!principal.canAccessCase(ctx.getOrgId(), ctx.getOrgPath(), ctx.getHandlerIds())) {
            throw new BizException(403, "无权对案件 " + ctx.getCaseId() + " 执行" + action + "（ABAC 权限拦截：非本案承办民警或上级审核员）");
        }
    }

    /**
     * 4 层审讯分析流水线核心执行体（事件驱动与 HTTP 直触两条路径共用，在已持有文档锁与 GPU 配额租约的保护下运行）。
     *
     * <p>执行阶段：阶段 0 拉取权威正文 → 阶段 1 L0 AC 自动机 → 阶段 2 L1 三路并行 + OCC 对账 →
     * 阶段 3 L2 矛盾/量裁 → 阶段 4 L3 追问/报告。
     *
     * <p>每次执行（含防抖合并槽自动续跑）均在入口重新从 {@code biz-server} 拉取最新权威落盘正文，杜绝闭包捕获旧版笔录，
     * 且彻底移除旧版反向调用 {@code projectNote} 投影 ES 的职责倒挂，直接消费 {@code biz-server} 权威计算的 {@code totalChars / deltaChars}。
     */
    private void executePipelineInternal(AnalysisModels.AnalyzeTriggerRequest req) {
        String clientId = (req.getClientId() == null || req.getClientId().isBlank())
                ? SseSessionManager.inquestChannelKey(req.getInquestId())
                : req.getClientId();
        boolean manualOrFinish = req.getTriggerType() >= 2;
        String runId = "RUN_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        sseSessionManager.markRunStart(clientId);
        try {
            // ==================== 阶段 0：实时拉取 biz-server 权威已落盘正文与低字数门控 ====================
            BizContractDtos.InquestContextResponse ctxResp = contextLoader.loadFullContext(req.getInquestId());
            InquestContext ctx = ctxResp.getContext();
            sseSessionManager.emit(clientId, "ANALYSIS_STARTED", Map.of(
                    "runId", runId,
                    "inquestId", ctx.getInquestId(),
                    "documentId", ctx.getDocumentId(),
                    "caseId", ctx.getCaseId(),
                    "triggerType", req.getTriggerType(),
                    "source", req.getTriggerSource() == null ? "MANUAL" : req.getTriggerSource(),
                    "eventId", req.getEventId() == null ? "" : req.getEventId()
            ));

            // 100% 以 biz-server MySQL 已落盘正文为唯一真相源（仅当库内为空时兼容兜底请求体片段）
            List<String> rawSegments = (ctxResp.getRawHtmlSegments() != null && !ctxResp.getRawHtmlSegments().isEmpty())
                    ? ctxResp.getRawHtmlSegments()
                    : req.getNoteSegments();
            List<NoteQaVo> lines = NoteHtmlParser.parseSegments(rawSegments);
            if (lines.isEmpty()) {
                sseSessionManager.emit(clientId, "ERROR", Map.of("message", "笔录内容为空，无法分析"));
                return;
            }

            // 直接采用 biz-server 保存投影阶段权威计算的字数增量（避免重复投影导致 delta 归零误杀 50 字门控）
            String startNoteHash = computeNoteHash(lines);
            int parsedTotal = lines.stream().mapToInt(l -> l.getPlainText().length()).sum();
            int totalChars = req.getTotalChars() != null ? req.getTotalChars() : parsedTotal;
            int deltaChars = req.getDeltaChars() != null ? req.getDeltaChars() : parsedTotal;
            sseSessionManager.emit(clientId, "NOTE_PARSED", Map.of(
                    "runId", runId,
                    "noteHash", startNoteHash,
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
            // STRICT 轨道：100% 确定性红线硬错字，提前赋指纹并滤除已忽略项/继承历史处置态后秒推前端标红
            List<AnalysisModels.QcItem> rawStrictItems = l0.strictHits().stream()
                    .map(l1Service::toStrictQcItem)
                    .toList();
            List<AnalysisModels.QcItem> strictQcItems = resultStore.filterAndEnrichL0Items(ctx.getDocumentId(), rawStrictItems, lines);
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

            // W3：条件触发的涉法表述合规核查（检索 rag-server Top-5 法条并反查核验 law_id 防编造，65s 超时降级空列表）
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

            // 【OCC 乐观并发核验】：在 L1 耗时期间民警可能已采纳替换了 L0 红线错字或静默保存了新版正文；
            // 写 ES 与推 QC_DONE 前实时复读 biz-server 权威正文，若版本变化则以 0 GPU 毫秒重扫 L0 并对账裁剪 W1/W3 过期项，彻底根治过期告警回魂
            List<NoteQaVo> currentLines = lines;
            String currentNoteHash = startNoteHash;
            List<AnalysisModels.QcItem> effectiveStrict = strictQcItems;
            try {
                BizContractDtos.InquestContextResponse latestCtx = contextLoader.loadFullContext(req.getInquestId());
                if (latestCtx != null && latestCtx.getRawHtmlSegments() != null && !latestCtx.getRawHtmlSegments().isEmpty()) {
                    List<NoteQaVo> refreshedLines = NoteHtmlParser.parseSegments(latestCtx.getRawHtmlSegments());
                    String latestHash = computeNoteHash(refreshedLines);
                    if (!latestHash.equals(startNoteHash)) {
                        log.info("[Pipeline OCC] Note mutated during L1 runId={} docId={} ({} -> {}), reconciling L0+L1 diagnostics against latest text",
                                runId, ctx.getDocumentId(), startNoteHash.substring(0, 8), latestHash.substring(0, 8));
                        currentLines = refreshedLines;
                        currentNoteHash = latestHash;
                        AcTypoEngine.ScanResult refreshedL0 = acTypoEngine.scan(currentLines, ctx);
                        List<AnalysisModels.QcItem> refreshedStrictRaw = refreshedL0.strictHits().stream()
                                .map(l1Service::toStrictQcItem)
                                .toList();
                        effectiveStrict = resultStore.filterAndEnrichL0Items(ctx.getDocumentId(), refreshedStrictRaw, currentLines);
                    }
                }
            } catch (Exception ex) {
                log.debug("OCC refresh before QC_DONE skipped for runId={}: {}", runId, ex.getMessage());
            }

            // 合并最新 L0 红线错字 + 经最新权威正文对账后的 W1 语境错词与 W3 涉法质检，执行上下文指纹去重/滤忽略集并落 ES
            List<AnalysisModels.QcItem> allQc = new ArrayList<>(effectiveStrict);
            allQc.addAll(AnalysisResultStore.reconcileQcAgainstLines(fW1.join(), currentLines));
            allQc.addAll(AnalysisResultStore.reconcileQcAgainstLines(fW3.join(), currentLines));
            List<AnalysisModels.QcItem> persistedQc = resultStore.persistQcItemsIdempotent(ctx, allQc, currentLines);

            L1QualityCheckService.W2Output w2 = fW2.join();
            boolean partialDegraded = w2.degraded();
            if (!currentNoteHash.equals(startNoteHash)) {
                realignElementOffsets(w2.elements(), currentLines);
            }
            resultStore.persistElementsIdempotent(ctx, w2.elements());

            if (w2.factCard() != null) {
                // 事实卡双写落库（ES 持久 + Redis 2h Cache-Aside）
                resultStore.saveFactCard(w2.factCard());
                // 旁路异步推全案事实卡至 biz-server 重建 Neo4j 案件关系图谱，不阻塞主分析链路
                List<AnalysisModels.FactCard> allCaseCards = resultStore.loadCaseFactCards(ctx.getCaseId());
                CompletableFuture.runAsync(() -> bizClient.triggerGraphRebuild(toGraphRebuildRequest(ctx, allCaseCards)), dagWorkerExecutor);
            }

            // 实时推送 L1 完整质检结果，让办案民警先看到错词、要素矩阵与事实卡，无需干等 L2/L3
            sseSessionManager.emit(clientId, "QC_DONE", Map.of(
                    "runId", runId,
                    "noteHash", currentNoteHash,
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

            // L2-A：开启思考模式排查本笔录内部前后矛盾及跨同案笔录供述冲突（120s 超时降级；基于最新对齐正文定位）
            final List<NoteQaVo> l2Lines = currentLines;
            CompletableFuture<List<AnalysisModels.ConflictItem>> fConflict = CompletableFuture
                    .supplyAsync(() -> l2Service.runL2Conflict(ctx, l2Lines, sharedSystemPrefix, siblingCards, clientId), dagWorkerExecutor)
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
            // 无论正常完成还是异常中断，常驻笔录频道仅复位 runActive 不关闭连接，一次性会话则完结 SSE 流；外层锁/配额/防抖续跑由 GpuQuotaDebounceService.finally 严格接管
            sseSessionManager.complete(clientId);
        }
    }

    /** 计算清洗后权威笔录正文的内容版本号 MD5，用于流水线乐观并发（OCC）变更检测 */
    private static String computeNoteHash(List<NoteQaVo> lines) {
        StringBuilder sb = new StringBuilder();
        if (lines != null) {
            for (NoteQaVo l : lines) {
                sb.append(l.getQaId()).append(':').append(l.getPlainText()).append('\n');
            }
        }
        return PiiMaskUtil.md5Hex(sb.toString());
    }

    /** 当笔录正文在 L1 执行期间发生采纳替换时，将六要素证据引文坐标重校准至最新正文 */
    private static void realignElementOffsets(List<AnalysisModels.ElementCheckItem> elements, List<NoteQaVo> currentLines) {
        if (elements == null || elements.isEmpty() || currentLines == null) {
            return;
        }
        Map<String, String> textByQa = new java.util.HashMap<>();
        for (NoteQaVo l : currentLines) {
            textByQa.put(l.getQaId(), l.getPlainText());
        }
        for (AnalysisModels.ElementCheckItem el : elements) {
            String lineText = textByQa.get(el.getQaId());
            if (lineText == null || el.getQuote() == null || el.getQuote().isBlank()) {
                continue;
            }
            int pos = AnalysisResultStore.resolveExactOffset(lineText, el.getQuote(), el.getStartOffset());
            if (pos >= 0) {
                el.setStartOffset(pos);
                el.setEndOffset(pos + el.getQuote().length());
                el.setLocateFlg(1);
            }
        }
    }

    /**
     * 将 AI 侧全案 {@link AnalysisModels.FactCard} 列表转换为 {@code biz-server} 约定的 Neo4j 图谱重建请求 DTO。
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
