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
 * 4 层审讯分析流水线纯 DAG 编排器（属于 Workflow 引擎，确定性内部 RPC 调 8083/8084，绝不绕 MCP）。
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

    private final ExecutorService pipelineExecutor;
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

    public Map<String, Object> triggerAsync(AnalysisModels.AnalyzeTriggerRequest req) {
        BizContractDtos.InquestContextResponse ctxResp = contextLoader.loadFullContext(req.getInquestId());
        InquestContext ctx = ctxResp.getContext();
        String clientId = (req.getClientId() == null || req.getClientId().isBlank())
                ? "SSE_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12)
                : req.getClientId();
        req.setClientId(clientId);

        sseSessionManager.createSession(clientId);

        boolean manual = req.getTriggerType() >= 2;
        long reqTs = System.currentTimeMillis();
        try {
            pipelineExecutor.execute(() -> quotaDebounceService.submitWithDebounce(
                    ctx.getDocumentId(),
                    manual,
                    reqTs,
                    req,
                    AnalysisModels.AnalyzeTriggerRequest.class,
                    r -> executePipelineInternal(r, ctxResp),
                    busyMsg -> {
                        sseSessionManager.emit(clientId, "QUEUED_MERGED", Map.of("message", busyMsg));
                        sseSessionManager.complete(clientId);
                    }
            ));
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

    public Map<String, Object> runPipelineSyncForEval(InquestContext ctx, List<String> noteSegments) {
        List<NoteQaVo> lines = NoteHtmlParser.parseSegments(noteSegments);
        AcTypoEngine.ScanResult l0 = acTypoEngine.scan(lines, ctx);
        String systemPrompt = contextLoader.buildSharedSystemPrefix(ctx, lines);

        List<AnalysisModels.QcItem> qcItems = new ArrayList<>();
        for (AcTypoEngine.StrictHit hit : l0.strictHits()) {
            qcItems.add(l1Service.toStrictQcItem(hit));
        }
        qcItems.addAll(l1Service.runW1TextNorm(ctx, lines, systemPrompt, l0.contextualRules(), null));

        List<BizContractDtos.ElementDictDto> elementDict = contextLoader.loadApplicableElements(ctx);
        L1QualityCheckService.W2Output w2 = l1Service.runW2ElementsAndFact(ctx, lines, systemPrompt, elementDict, null);
        List<AnalysisModels.ConflictItem> conflicts = l2Service.runL2Conflict(ctx, lines, systemPrompt, List.of(), null);

        return Map.of(
                "qcItems", qcItems,
                "elements", w2.elements(),
                "conflicts", conflicts
        );
    }

    public Map<String, Object> printCheck(AnalysisModels.PrintCheckRequest req) {
        return printComplianceService.printCheck(req);
    }

    private void executePipelineInternal(AnalysisModels.AnalyzeTriggerRequest req,
                                         BizContractDtos.InquestContextResponse ctxResp) {
        InquestContext ctx = ctxResp.getContext();
        String clientId = req.getClientId();
        boolean manualOrFinish = req.getTriggerType() >= 2;
        try {
            List<String> rawSegments = (req.getNoteSegments() != null && !req.getNoteSegments().isEmpty())
                    ? req.getNoteSegments()
                    : ctxResp.getRawHtmlSegments();
            List<NoteQaVo> lines = NoteHtmlParser.parseSegments(rawSegments);
            if (lines.isEmpty()) {
                sseSessionManager.emit(clientId, "ERROR", Map.of("message", "笔录内容为空，无法分析"));
                return;
            }

            // 投影 ES lg_note_qa（归属 8083 biz-server 独占）+ 算 50 字增量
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

            if (!manualOrFinish && totalChars < 50) {
                sseSessionManager.emit(clientId, "FINAL_SUCCESS", Map.of(
                        "skipped", true,
                        "reason", "自动保存全文不足 50 字，跳过大模型调用以节省算力"
                ));
                return;
            }

            long l0Start = System.currentTimeMillis();
            AcTypoEngine.ScanResult l0 = acTypoEngine.scan(lines, ctx);
            List<AnalysisModels.QcItem> strictQcItems = l0.strictHits().stream()
                    .map(l1Service::toStrictQcItem)
                    .toList();
            sseSessionManager.emit(clientId, "QC_TYPO_RULE", Map.of(
                    "costMs", System.currentTimeMillis() - l0Start,
                    "strictItems", strictQcItems,
                    "triggeredContextRules", l0.contextualRules()
            ));

            String sharedSystemPrefix = contextLoader.buildSharedSystemPrefix(ctx, lines);
            List<BizContractDtos.ElementDictDto> elementDict = ctxResp.getApplicableElements() == null
                    ? List.of() : ctxResp.getApplicableElements();
            boolean needLawCheck = l1Service.hasLawMention(lines);

            CompletableFuture<List<AnalysisModels.QcItem>> fW1 = CompletableFuture
                    .supplyAsync(() -> l1Service.runW1TextNorm(ctx, lines, sharedSystemPrefix, l0.contextualRules(), clientId), dagWorkerExecutor)
                    .orTimeout(30, TimeUnit.SECONDS)
                    .exceptionally(ex -> {
                        log.warn("L1-W1 degraded: {}", ex.getMessage());
                        return List.of();
                    });

            CompletableFuture<L1QualityCheckService.W2Output> fW2 = CompletableFuture
                    .supplyAsync(() -> l1Service.runW2ElementsAndFact(ctx, lines, sharedSystemPrefix, elementDict, clientId), dagWorkerExecutor)
                    .orTimeout(65, TimeUnit.SECONDS)
                    .exceptionally(ex -> {
                        log.warn("L1-W2 degraded: {}", ex.getMessage());
                        return new L1QualityCheckService.W2Output(List.of(), null, true);
                    });

            CompletableFuture<List<AnalysisModels.QcItem>> fW3 = needLawCheck
                    ? CompletableFuture
                    .supplyAsync(() -> l1Service.runW3LawCheck(ctx, lines, sharedSystemPrefix, clientId), dagWorkerExecutor)
                    .orTimeout(65, TimeUnit.SECONDS)
                    .exceptionally(ex -> {
                        log.warn("L1-W3 degraded: {}", ex.getMessage());
                        return List.of();
                    })
                    : CompletableFuture.completedFuture(List.of());

            CompletableFuture.allOf(fW1, fW2, fW3).join();

            List<AnalysisModels.QcItem> allQc = new ArrayList<>(strictQcItems);
            allQc.addAll(fW1.join());
            allQc.addAll(fW3.join());
            List<AnalysisModels.QcItem> persistedQc = resultStore.persistQcItemsIdempotent(ctx, allQc);

            L1QualityCheckService.W2Output w2 = fW2.join();
            boolean partialDegraded = w2.degraded();
            resultStore.persistElementsIdempotent(ctx, w2.elements());

            if (w2.factCard() != null) {
                resultStore.saveFactCard(w2.factCard());
                // 旁路异步推全案事实卡至 8083 biz-server 重建 Neo4j 图谱
                List<AnalysisModels.FactCard> allCaseCards = resultStore.loadCaseFactCards(ctx.getCaseId());
                CompletableFuture.runAsync(() -> bizClient.triggerGraphRebuild(toGraphRebuildRequest(ctx, allCaseCards)), dagWorkerExecutor);
            }

            sseSessionManager.emit(clientId, "QC_DONE", Map.of(
                    "qcItems", persistedQc,
                    "elements", w2.elements(),
                    "factCard", w2.factCard() == null ? Map.of() : w2.factCard(),
                    "lawCheckTriggered", needLawCheck
            ));

            boolean runDeepLayers = manualOrFinish || deltaChars >= 50;
            if (!runDeepLayers || w2.factCard() == null) {
                sseSessionManager.emit(clientId, "FINAL_SUCCESS", Map.of(
                        "partialFlg", partialDegraded ? 1 : 0,
                        "deepLayerSkipped", true,
                        "reason", w2.factCard() == null ? "L1事实卡提取降级，跳过深度推理" : "增量不足 50 字，仅完成 L0+L1 实时质检"
                ));
                return;
            }

            List<AnalysisModels.FactCard> siblingCards = resultStore.loadCaseFactCards(ctx.getCaseId()).stream()
                    .filter(fc -> !ctx.getDocumentId().equals(fc.getDocumentId()))
                    .toList();

            List<AnalysisModels.ElementCheckItem> missingElements = w2.elements().stream()
                    .filter(e -> e.getCoverStatus() == 0)
                    .toList();

            CompletableFuture<List<AnalysisModels.ConflictItem>> fConflict = CompletableFuture
                    .supplyAsync(() -> l2Service.runL2Conflict(ctx, lines, sharedSystemPrefix, siblingCards, clientId), dagWorkerExecutor)
                    .orTimeout(120, TimeUnit.SECONDS)
                    .exceptionally(ex -> {
                        log.warn("L2-A Conflict degraded: {}", ex.getMessage());
                        return List.of();
                    });

            CompletableFuture<AnalysisModels.SentencingResult> fSentencing = CompletableFuture
                    .supplyAsync(() -> l2Service.runL2Sentencing(ctx, sharedSystemPrefix, manualOrFinish, w2.elements(), missingElements, clientId), dagWorkerExecutor)
                    .orTimeout(90, TimeUnit.SECONDS)
                    .exceptionally(ex -> {
                        log.warn("L2-B Sentencing degraded: {}", ex.getMessage());
                        return AnalysisModels.SentencingResult.builder()
                                .skipped(true).skipReason("量裁模型调用超时降级").build();
                    });

            CompletableFuture.allOf(fConflict, fSentencing).join();
            List<AnalysisModels.ConflictItem> conflicts = resultStore.persistConflictsWithDedup(ctx, fConflict.join());
            AnalysisModels.SentencingResult sentencing = fSentencing.join();

            sseSessionManager.emit(clientId, "L2_DONE", Map.of(
                    "conflicts", conflicts,
                    "sentencing", sentencing
            ));

            CompletableFuture<List<AnalysisModels.SuggestionItem>> fSuggestion = CompletableFuture
                    .supplyAsync(() -> l3Service.runL3Suggestion(ctx, sharedSystemPrefix, missingElements, conflicts, siblingCards, clientId), dagWorkerExecutor)
                    .orTimeout(65, TimeUnit.SECONDS)
                    .exceptionally(ex -> {
                        log.warn("L3-A Suggestion degraded: {}", ex.getMessage());
                        return List.of();
                    });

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

            sseSessionManager.emit(clientId, "FINAL_SUCCESS", Map.of(
                    "partialFlg", partialDegraded ? 1 : 0,
                    "suggestions", fSuggestion.join(),
                    "report", fReport.join()
            ));
        } catch (Exception e) {
            log.error("Pipeline execution error for clientId={}", clientId, e);
            sseSessionManager.emit(clientId, "ERROR", Map.of("message", e.getMessage()));
        } finally {
            sseSessionManager.complete(clientId);
        }
    }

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
