package com.lexguard.server.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lexguard.common.api.BizException;
import com.lexguard.common.entity.CaseInfoEntity;
import com.lexguard.common.entity.ElementDictEntity;
import com.lexguard.common.entity.InquestInfoEntity;
import com.lexguard.common.entity.PersonInfoEntity;
import com.lexguard.common.entity.PrintAuditEntity;
import com.lexguard.common.model.InquestContext;
import com.lexguard.common.model.NoteQaVo;
import com.lexguard.common.prompt.PromptTemplateProvider;
import com.lexguard.common.security.PoliceContextHolder;
import com.lexguard.common.security.PolicePrincipal;
import com.lexguard.common.util.NoteHtmlParser;
import com.lexguard.common.util.PiiMaskUtil;
import com.lexguard.rag.config.LexGuardLlmProperties;
import com.lexguard.rag.model.LawCitationVerifyResult;
import com.lexguard.rag.model.LawSearchHit;
import com.lexguard.rag.model.LawSearchTrace;
import com.lexguard.rag.service.LawCitationVerifier;
import com.lexguard.rag.service.LawHybridSearchService;
import com.lexguard.server.mapper.CaseInfoMapper;
import com.lexguard.server.mapper.ElementDictMapper;
import com.lexguard.server.mapper.InquestInfoMapper;
import com.lexguard.server.mapper.PersonInfoMapper;
import com.lexguard.server.mapper.PrintAuditMapper;
import com.lexguard.server.model.AnalysisModels;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 4 层审讯分析流水线编排引擎（L0 -> L1 三路并行 -> L2 双路开思考 -> L3 追问+8章报告）：
 * - 严格按设计说明书落实：共享静态 system Prefix Caching、增量 50 字门控、正则按需触发法条检查、
 *   行政案件核心四要素齐备门控量裁、三级重定位、服务端 law_id 反查、单路独立超时降级与打印签字强拦截。
 */
@Slf4j
@Service
public class FourLayerOrchestrator {

    private static final Pattern LAW_TRIGGER_PATTERN = Pattern.compile("法|条|罪|款|治安管理|刑法|拘留|罚款|判刑");

    private final InquestInfoMapper inquestMapper;
    private final CaseInfoMapper caseMapper;
    private final PersonInfoMapper personMapper;
    private final ElementDictMapper elementDictMapper;
    private final PrintAuditMapper printAuditMapper;

    private final AcTypoEngine acTypoEngine;
    private final PromptTemplateProvider promptManager;
    private final BailianPipelineLlmClient llmClient;
    private final LexGuardLlmProperties llmProps;
    private final LawHybridSearchService lawSearchService;
    private final LawCitationVerifier lawCitationVerifier;
    private final EvidenceLocateService locateService;
    private final NoteProjectionAndResultStore resultStore;
    private final CaseGraphService caseGraphService;
    private final SseSessionManager sseSessionManager;
    private final GpuQuotaDebounceService quotaDebounceService;
    private final ObjectMapper objectMapper;

    private final ExecutorService pipelineExecutor;
    private final ExecutorService dagWorkerExecutor;

    public FourLayerOrchestrator(InquestInfoMapper inquestMapper,
                                 CaseInfoMapper caseMapper,
                                 PersonInfoMapper personMapper,
                                 ElementDictMapper elementDictMapper,
                                 PrintAuditMapper printAuditMapper,
                                 AcTypoEngine acTypoEngine,
                                 PromptTemplateProvider promptManager,
                                 BailianPipelineLlmClient llmClient,
                                 LexGuardLlmProperties llmProps,
                                 LawHybridSearchService lawSearchService,
                                 LawCitationVerifier lawCitationVerifier,
                                 EvidenceLocateService locateService,
                                 NoteProjectionAndResultStore resultStore,
                                 CaseGraphService caseGraphService,
                                 SseSessionManager sseSessionManager,
                                 GpuQuotaDebounceService quotaDebounceService,
                                 ObjectMapper objectMapper,
                                 @Qualifier("pipelineExecutor") ExecutorService pipelineExecutor,
                                 @Qualifier("dagWorkerExecutor") ExecutorService dagWorkerExecutor) {
        this.inquestMapper = inquestMapper;
        this.caseMapper = caseMapper;
        this.personMapper = personMapper;
        this.elementDictMapper = elementDictMapper;
        this.printAuditMapper = printAuditMapper;
        this.acTypoEngine = acTypoEngine;
        this.promptManager = promptManager;
        this.llmClient = llmClient;
        this.llmProps = llmProps;
        this.lawSearchService = lawSearchService;
        this.lawCitationVerifier = lawCitationVerifier;
        this.locateService = locateService;
        this.resultStore = resultStore;
        this.caseGraphService = caseGraphService;
        this.sseSessionManager = sseSessionManager;
        this.quotaDebounceService = quotaDebounceService;
        this.objectMapper = objectMapper;
        this.pipelineExecutor = pipelineExecutor;
        this.dagWorkerExecutor = dagWorkerExecutor;
    }

    public Map<String, Object> triggerAsync(AnalysisModels.AnalyzeTriggerRequest req) {
        InquestContext ctx = loadAuthoritativeContext(req.getInquestId());
        String clientId = (req.getClientId() == null || req.getClientId().isBlank())
                ? "SSE_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12)
                : req.getClientId();
        req.setClientId(clientId);

        // 先创建带事件回放缓冲的 SSE 会话，杜绝前端建连前 <10ms 事件丢失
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
                    r -> executePipelineInternal(r, ctx),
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

    /**
     * 同步运行核心流水线（供离线 Eval 评测或单测直接复用，返回完整结构化汇总）。
     */
    public Map<String, Object> runPipelineSyncForEval(InquestContext ctx, List<String> noteSegments) {
        List<NoteQaVo> lines = NoteHtmlParser.parseSegments(noteSegments);
        AcTypoEngine.ScanResult l0 = acTypoEngine.scan(lines, ctx);
        String systemPrompt = buildSharedSystemPrefix(ctx, lines);

        List<AnalysisModels.QcItem> qcItems = new ArrayList<>();
        for (AcTypoEngine.StrictHit hit : l0.strictHits()) {
            qcItems.add(toStrictQcItem(hit));
        }
        List<AnalysisModels.QcItem> w1Items = runW1TextNorm(ctx, lines, systemPrompt, l0.contextualRules(), null);
        qcItems.addAll(w1Items);

        List<ElementDictEntity> elementDict = loadApplicableElements(ctx);
        W2Output w2 = runW2ElementsAndFact(ctx, lines, systemPrompt, elementDict, null);
        List<AnalysisModels.ConflictItem> conflicts = runL2Conflict(ctx, lines, systemPrompt, List.of(), null);

        return Map.of(
                "qcItems", qcItems,
                "elements", w2.elements(),
                "conflicts", conflicts
        );
    }

    private void executePipelineInternal(AnalysisModels.AnalyzeTriggerRequest req, InquestContext ctx) {
        String clientId = req.getClientId();
        boolean manualOrFinish = req.getTriggerType() >= 2;
        try {
            // 1. 解析清洗富文本（前端未传时回退查权威库）
            List<String> rawSegments = (req.getNoteSegments() != null && !req.getNoteSegments().isEmpty())
                    ? req.getNoteSegments()
                    : loadRawHtmlSegmentsFromDb(ctx.getInquestId());
            List<NoteQaVo> lines = NoteHtmlParser.parseSegments(rawSegments);
            if (lines.isEmpty()) {
                sseSessionManager.emit(clientId, "ERROR", Map.of("message", "笔录内容为空，无法分析"));
                return;
            }

            // 投影 ES lg_note_qa + 计算 50 字增量门槛
            int totalChars = lines.stream().mapToInt(l -> l.getPlainText().length()).sum();
            int deltaChars = resultStore.projectNoteAndComputeDeltaChars(ctx, lines);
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

            // 2. L0 AC 自动机（<10ms，STRICT 直出 + CONTEXTUAL 粗筛规则）
            long l0Start = System.currentTimeMillis();
            AcTypoEngine.ScanResult l0 = acTypoEngine.scan(lines, ctx);
            List<AnalysisModels.QcItem> strictQcItems = l0.strictHits().stream()
                    .map(this::toStrictQcItem)
                    .toList();
            sseSessionManager.emit(clientId, "QC_TYPO_RULE", Map.of(
                    "costMs", System.currentTimeMillis() - l0Start,
                    "strictItems", strictQcItems,
                    "triggeredContextRules", l0.contextualRules()
            ));

            // 构造全流水线一字不差的共享 system 前缀（最大化 Prefix Caching）
            String sharedSystemPrefix = buildSharedSystemPrefix(ctx, lines);
            List<ElementDictEntity> elementDict = loadApplicableElements(ctx);
            boolean needLawCheck = lines.stream().anyMatch(l -> LAW_TRIGGER_PATTERN.matcher(l.getPlainText()).find());

            // 3. L1 三路并行（独立超时降级，互不拖垮）
            CompletableFuture<List<AnalysisModels.QcItem>> fW1 = CompletableFuture
                    .supplyAsync(() -> runW1TextNorm(ctx, lines, sharedSystemPrefix, l0.contextualRules(), clientId), dagWorkerExecutor)
                    .orTimeout(30, TimeUnit.SECONDS)
                    .exceptionally(ex -> {
                        log.warn("L1-W1 degraded: {}", ex.getMessage());
                        return List.of();
                    });

            CompletableFuture<W2Output> fW2 = CompletableFuture
                    .supplyAsync(() -> runW2ElementsAndFact(ctx, lines, sharedSystemPrefix, elementDict, clientId), dagWorkerExecutor)
                    .orTimeout(65, TimeUnit.SECONDS)
                    .exceptionally(ex -> {
                        log.warn("L1-W2 degraded: {}", ex.getMessage());
                        return new W2Output(List.of(), null, true);
                    });

            CompletableFuture<List<AnalysisModels.QcItem>> fW3 = needLawCheck
                    ? CompletableFuture
                    .supplyAsync(() -> runW3LawCheck(ctx, lines, sharedSystemPrefix, clientId), dagWorkerExecutor)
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

            W2Output w2 = fW2.join();
            boolean partialDegraded = w2.degraded();
            resultStore.persistElementsIdempotent(ctx, w2.elements());

            if (w2.factCard() != null) {
                resultStore.saveFactCard(w2.factCard());
                caseGraphService.rebuildCaseGraphAsync(ctx);
            }

            sseSessionManager.emit(clientId, "QC_DONE", Map.of(
                    "qcItems", persistedQc,
                    "elements", w2.elements(),
                    "factCard", w2.factCard() == null ? Map.of() : w2.factCard(),
                    "lawCheckTriggered", needLawCheck
            ));

            // 4. 增量 >= 50 字 或 手动/结束触发才进入 L2 & L3
            boolean runDeepLayers = manualOrFinish || deltaChars >= 50;
            if (!runDeepLayers || w2.factCard() == null) {
                sseSessionManager.emit(clientId, "FINAL_SUCCESS", Map.of(
                        "partialFlg", partialDegraded ? 1 : 0,
                        "deepLayerSkipped", true,
                        "reason", w2.factCard() == null ? "L1事实卡提取降级，跳过深度推理" : "增量不足 50 字，仅完成 L0+L1 实时质检"
                ));
                return;
            }

            // 拉取同案其他笔录 FactCard（如 D002 证人笔录）
            List<AnalysisModels.FactCard> siblingCards = resultStore.loadCaseFactCards(ctx.getCaseId()).stream()
                    .filter(fc -> !ctx.getDocumentId().equals(fc.getDocumentId()))
                    .toList();

            // 5. L2 双路并行（开思考模式，均走 stream=true 收集）
            List<AnalysisModels.ElementCheckItem> missingElements = w2.elements().stream()
                    .filter(e -> e.getCoverStatus() == 0)
                    .toList();

            CompletableFuture<List<AnalysisModels.ConflictItem>> fConflict = CompletableFuture
                    .supplyAsync(() -> runL2Conflict(ctx, lines, sharedSystemPrefix, siblingCards, clientId), dagWorkerExecutor)
                    .orTimeout(120, TimeUnit.SECONDS)
                    .exceptionally(ex -> {
                        log.warn("L2-A Conflict degraded: {}", ex.getMessage());
                        return List.of();
                    });

            CompletableFuture<AnalysisModels.SentencingResult> fSentencing = CompletableFuture
                    .supplyAsync(() -> runL2Sentencing(ctx, sharedSystemPrefix, manualOrFinish, w2.elements(), missingElements, clientId), dagWorkerExecutor)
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

            // 6. L3 并行（追问建议 + 8章分析报告）
            CompletableFuture<List<AnalysisModels.SuggestionItem>> fSuggestion = CompletableFuture
                    .supplyAsync(() -> runL3Suggestion(ctx, sharedSystemPrefix, missingElements, conflicts, siblingCards, clientId), dagWorkerExecutor)
                    .orTimeout(65, TimeUnit.SECONDS)
                    .exceptionally(ex -> {
                        log.warn("L3-A Suggestion degraded: {}", ex.getMessage());
                        return List.of();
                    });

            CompletableFuture<AnalysisModels.AnalysisReportResult> fReport = manualOrFinish
                    ? CompletableFuture
                    .supplyAsync(() -> runL3Report(ctx, sharedSystemPrefix, w2, conflicts, sentencing, clientId), dagWorkerExecutor)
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

    /**
     * 打印签字前同步强拦截校验（硬红线错字 + 必填要素缺失；强制打印写 lg_print_audit 审计留痕）。
     */
    public Map<String, Object> printCheck(AnalysisModels.PrintCheckRequest req) {
        InquestContext ctx = loadAuthoritativeContext(req.getInquestId());
        List<String> rawSegments = (req.getNoteSegments() != null && !req.getNoteSegments().isEmpty())
                ? req.getNoteSegments()
                : loadRawHtmlSegmentsFromDb(ctx.getInquestId());
        List<NoteQaVo> lines = NoteHtmlParser.parseSegments(rawSegments);

        Set<String> ignored = resultStore.getIgnoredFingerprints(ctx.getDocumentId());
        AcTypoEngine.ScanResult l0 = acTypoEngine.scan(lines, ctx);
        List<AcTypoEngine.StrictHit> unresolvedTypos = l0.strictHits().stream()
                .filter(h -> {
                    String fp = PiiMaskUtil.md5Hex(ctx.getDocumentId() + "|" + h.getQaId() + "|" + h.getWrongText() + "|0");
                    return !ignored.contains(fp);
                })
                .toList();

        List<AnalysisModels.ElementCheckItem> missingRequired = resultStore.loadLatestElements(ctx.getDocumentId()).stream()
                .filter(e -> e.getIsRequired() == 1 && e.getCoverStatus() == 0)
                .toList();

        boolean blocked = !unresolvedTypos.isEmpty() || !missingRequired.isEmpty();
        List<String> reasons = new ArrayList<>();
        if (!unresolvedTypos.isEmpty()) {
            reasons.add("存在 " + unresolvedTypos.size() + " 处未处置红线硬错字："
                    + unresolvedTypos.stream().map(h -> h.getWrongText() + "->" + h.getSuggestText()).collect(Collectors.joining("、")));
        }
        if (!missingRequired.isEmpty()) {
            reasons.add("缺失 " + missingRequired.size() + " 项必填法定要素："
                    + missingRequired.stream().map(AnalysisModels.ElementCheckItem::getElementName).collect(Collectors.joining("、")));
        }
        String reasonSummary = reasons.isEmpty() ? "通过全部打印前合规检查" : String.join("；", reasons);

        if (blocked) {
            PolicePrincipal principal = PoliceContextHolder.getPrincipal();
            PrintAuditEntity audit = new PrintAuditEntity();
            audit.setDocumentId(ctx.getDocumentId());
            audit.setCaseId(ctx.getCaseId());
            audit.setOperatorId(principal == null ? "UNKNOWN" : principal.userId());
            audit.setBlockReason(reasonSummary);
            audit.setForceFlag(req.isForcePrint() ? 1 : 0);
            audit.setForceRemark(req.getForceRemark());
            printAuditMapper.insert(audit);
        }

        return Map.of(
                "blocked", blocked && !req.isForcePrint(),
                "forceAllowed", blocked && req.isForcePrint(),
                "reason", reasonSummary,
                "unresolvedStrictTypos", unresolvedTypos,
                "missingRequiredElements", missingRequired
        );
    }

    private List<AnalysisModels.QcItem> runW1TextNorm(InquestContext ctx,
                                                      List<NoteQaVo> lines,
                                                      String systemPrompt,
                                                      List<AcTypoEngine.ContextualRuleHit> contextRules,
                                                      String clientId) {
        try {
            String rulesText = contextRules.isEmpty()
                    ? "无特殊额外命中规则"
                    : contextRules.stream()
                    .map(r -> "- 命中词「" + r.getTriggerWord() + "」建议规范为「" + r.getSuggestWord() + "」：" + r.getRuleDesc())
                    .collect(Collectors.joining("\n"));
            String userPrompt = promptManager.render("W1_TEXT_NORM", Map.of("triggeredContextRules", rulesText));

            BailianPipelineLlmClient.LlmJsonResponse resp = llmClient.callJson(
                    "L1-W1_TEXT_NORM", llmProps.getLightModel(), ctx.getCaseId(),
                    systemPrompt, userPrompt, false, 28
            );
            emitTrace(clientId, resp.metrics());

            List<AnalysisModels.QcItem> out = new ArrayList<>();
            for (JsonNode node : resp.json().path("items")) {
                String wrong = node.path("wrongText").asText("");
                String quote = node.path("quote").asText(wrong);
                EvidenceLocateService.LocateResult loc = locateService.locate(node.path("qaId").asText(""), wrong.isBlank() ? quote : wrong, lines);
                out.add(AnalysisModels.QcItem.builder()
                        .qaId(loc.qaId())
                        .checkType(node.path("checkType").asInt(1))
                        .wrongText(wrong)
                        .suggestText(node.path("suggestText").asText(""))
                        .reason(node.path("reason").asText(""))
                        .quote(quote)
                        .startOffset(loc.startOffset())
                        .endOffset(loc.endOffset())
                        .locateFlg(loc.locateFlg())
                        .locateLevel(loc.level())
                        .build());
            }
            return out;
        } catch (Exception e) {
            log.warn("W1 text norm error: {}", e.getMessage());
            return List.of();
        }
    }

    private record W2Output(List<AnalysisModels.ElementCheckItem> elements, AnalysisModels.FactCard factCard, boolean degraded) {
    }

    private W2Output runW2ElementsAndFact(InquestContext ctx,
                                          List<NoteQaVo> lines,
                                          String systemPrompt,
                                          List<ElementDictEntity> elementDict,
                                          String clientId) {
        try {
            String dictJson = objectMapper.writeValueAsString(elementDict.stream().map(e -> Map.of(
                    "elementCode", e.getElementCode(),
                    "parentCode", e.getParentCode(),
                    "parentName", e.getParentName(),
                    "elementName", e.getElementName(),
                    "isRequired", e.getIsRequired()
            )).toList());
            String userPrompt = promptManager.render("W2_ELEMENT_AND_FACT", Map.of("elementDictJson", dictJson));

            BailianPipelineLlmClient.LlmJsonResponse resp = llmClient.callJson(
                    "L1-W2_ELEMENT_FACT", llmProps.getReasoningModel(), ctx.getCaseId(),
                    systemPrompt, userPrompt, false, 60
            );
            emitTrace(clientId, resp.metrics());

            Map<String, ElementDictEntity> dictByCode = elementDict.stream()
                    .collect(Collectors.toMap(ElementDictEntity::getElementCode, e -> e, (a, b) -> a));

            List<AnalysisModels.ElementCheckItem> elements = new ArrayList<>();
            for (JsonNode n : resp.json().path("elements")) {
                String code = n.path("elementCode").asText("");
                ElementDictEntity meta = dictByCode.get(code);
                String quote = n.path("quote").asText("");
                EvidenceLocateService.LocateResult loc = locateService.locate(n.path("qaId").asText(""), quote, lines);
                elements.add(AnalysisModels.ElementCheckItem.builder()
                        .elementCode(code)
                        .parentCode(meta != null ? meta.getParentCode() : "")
                        .parentName(meta != null ? meta.getParentName() : "")
                        .elementName(meta != null ? meta.getElementName() : code)
                        .isRequired(meta != null ? meta.getIsRequired() : 0)
                        .coverStatus(n.path("coverStatus").asInt(0))
                        .qaId(loc.qaId())
                        .quote(quote)
                        .startOffset(loc.startOffset())
                        .endOffset(loc.endOffset())
                        .locateFlg(loc.locateFlg())
                        .build());
            }

            List<AnalysisModels.FactEntry> facts = new ArrayList<>();
            for (JsonNode n : resp.json().path("facts")) {
                facts.add(AnalysisModels.FactEntry.builder()
                        .dim(n.path("dim").asText(""))
                        .value(n.path("value").asText(""))
                        .qaId(n.path("qaId").asText(""))
                        .quote(n.path("quote").asText(""))
                        .build());
            }

            List<AnalysisModels.ExtractedEntity> entities = new ArrayList<>();
            for (JsonNode n : resp.json().path("entities")) {
                entities.add(AnalysisModels.ExtractedEntity.builder()
                        .name(n.path("name").asText(""))
                        .type(n.path("type").asText("PERSON"))
                        .role(n.path("role").asText(""))
                        .idNo(n.path("idNo").asText(""))
                        .build());
            }

            List<AnalysisModels.ExtractedRelation> relations = new ArrayList<>();
            for (JsonNode n : resp.json().path("relations")) {
                relations.add(AnalysisModels.ExtractedRelation.builder()
                        .from(n.path("from").asText(""))
                        .to(n.path("to").asText(""))
                        .relType(n.path("relType").asText("RELATED_TO"))
                        .confidence(n.path("confidence").asDouble(0.85))
                        .qaId(n.path("qaId").asText(""))
                        .quote(n.path("quote").asText(""))
                        .build());
            }

            AnalysisModels.FactCard factCard = AnalysisModels.FactCard.builder()
                    .documentId(ctx.getDocumentId())
                    .caseId(ctx.getCaseId())
                    .personId(ctx.getPersonId())
                    .personName(ctx.getPersonName())
                    .personIdNo(ctx.getPersonIdNo())
                    .personRole(ctx.getPersonRole())
                    .orgId(ctx.getOrgId())
                    .orgPath(ctx.getOrgPath())
                    .handlerIds(ctx.getHandlerIds())
                    .facts(facts)
                    .entities(entities)
                    .relations(relations)
                    .build();

            return new W2Output(elements, factCard, false);
        } catch (Exception e) {
            log.warn("W2 elements/fact error: {}", e.getMessage());
            return new W2Output(List.of(), null, true);
        }
    }

    private List<AnalysisModels.QcItem> runW3LawCheck(InquestContext ctx,
                                                      List<NoteQaVo> lines,
                                                      String systemPrompt,
                                                      String clientId) {
        try {
            String lawQuery = ctx.getCaseReason() + " " + lines.stream()
                    .map(NoteQaVo::getPlainText)
                    .filter(t -> LAW_TRIGGER_PATTERN.matcher(t).find())
                    .limit(3)
                    .collect(Collectors.joining(" "));
            LawSearchTrace trace = lawSearchService.search(lawQuery, List.of(), 5, false);
            if (trace.getResults().isEmpty()) {
                return List.of();
            }
            String lawsText = formatRagLaws(trace.getResults());
            String userPrompt = promptManager.render("W3_LAW_CHECK", Map.of("ragTop5Laws", lawsText));

            BailianPipelineLlmClient.LlmJsonResponse resp = llmClient.callJson(
                    "L1-W3_LAW_CHECK", llmProps.getReasoningModel(), ctx.getCaseId(),
                    systemPrompt, userPrompt, false, 60
            );
            emitTrace(clientId, resp.metrics());

            List<AnalysisModels.QcItem> out = new ArrayList<>();
            for (JsonNode n : resp.json().path("items")) {
                String wrong = n.path("wrongText").asText("");
                String quote = n.path("quote").asText(wrong);
                String legalSource = n.path("legalSource").asText("");
                LawCitationVerifyResult verified = lawCitationVerifier.verify(legalSource, trace.getResults());
                EvidenceLocateService.LocateResult loc = locateService.locate(n.path("qaId").asText(""), quote, lines);

                out.add(AnalysisModels.QcItem.builder()
                        .qaId(loc.qaId())
                        .checkType(3)
                        .wrongText(wrong)
                        .suggestText(n.path("suggestText").asText(""))
                        .reason(n.path("reason").asText(""))
                        .quote(quote)
                        .startOffset(loc.startOffset())
                        .endOffset(loc.endOffset())
                        .locateFlg(loc.locateFlg())
                        .locateLevel(loc.level())
                        .legalSource(verified.isVerified() ? legalSource : "")
                        .verifiedLawId(verified.isVerified() ? verified.getParentId() : null)
                        .verifiedLawName(verified.isVerified() ? verified.getLawName() : null)
                        .verifiedArticleNo(verified.isVerified() ? verified.getArticleNo() : null)
                        .build());
            }
            return out;
        } catch (Exception e) {
            log.warn("W3 law check error: {}", e.getMessage());
            return List.of();
        }
    }

    private List<AnalysisModels.ConflictItem> runL2Conflict(InquestContext ctx,
                                                            List<NoteQaVo> lines,
                                                            String systemPrompt,
                                                            List<AnalysisModels.FactCard> siblingCards,
                                                            String clientId) {
        try {
            String siblingJson = siblingCards.isEmpty()
                    ? "暂无同案他方笔录事实卡（仅深度排查本份笔录内部前后供述矛盾）"
                    : objectMapper.writeValueAsString(siblingCards.stream().map(fc -> Map.of(
                    "documentId", fc.getDocumentId(),
                    "personName", fc.getPersonName(),
                    "personRole", fc.getPersonRole(),
                    "facts", fc.getFacts() == null ? List.of() : fc.getFacts()
            )).toList());
            String userPrompt = promptManager.render("L2_CONFLICT", Map.of("sameCaseFactCards", siblingJson));

            BailianPipelineLlmClient.LlmJsonResponse resp = llmClient.callJson(
                    "L2-A_CONFLICT", llmProps.getReasoningModel(), ctx.getCaseId(),
                    systemPrompt, userPrompt, true, 115
            );
            emitTrace(clientId, resp.metrics());

            List<AnalysisModels.ConflictItem> out = new ArrayList<>();
            for (JsonNode n : resp.json().path("conflicts")) {
                String quoteA = n.path("quoteA").asText("");
                EvidenceLocateService.LocateResult locA = locateService.locate(n.path("qaIdA").asText(""), quoteA, lines);
                out.add(AnalysisModels.ConflictItem.builder()
                        .subType(n.path("subType").asText("L-05"))
                        .riskLevel(n.path("riskLevel").asInt(2))
                        .summary(n.path("summary").asText(""))
                        .qaIdA(locA.qaId())
                        .quoteA(quoteA)
                        .startOffsetA(locA.startOffset())
                        .endOffsetA(locA.endOffset())
                        .locateFlgA(locA.locateFlg())
                        .docIdB(n.path("docIdB").asText(ctx.getDocumentId()))
                        .qaIdB(n.path("qaIdB").asText(""))
                        .quoteB(n.path("quoteB").asText(""))
                        .build());
            }
            return out;
        } catch (Exception e) {
            log.warn("L2-A conflict error: {}", e.getMessage());
            return List.of();
        }
    }

    private AnalysisModels.SentencingResult runL2Sentencing(InquestContext ctx,
                                                            String systemPrompt,
                                                            boolean manualOrFinish,
                                                            List<AnalysisModels.ElementCheckItem> allElements,
                                                            List<AnalysisModels.ElementCheckItem> missingElements,
                                                            String clientId) {
        // 业务规则严格收敛在 Java 侧：仅放行手动/结束 + 行政案件 + 嫌疑人 + R01~R04 四大核心要素均已覆盖
        if (!manualOrFinish) {
            return AnalysisModels.SentencingResult.builder().skipped(true).skipReason("自动保存不触发智能量裁").build();
        }
        if (!"行政案件".equals(ctx.getCaseType()) || !"嫌疑人".equals(ctx.getPersonRole())) {
            return AnalysisModels.SentencingResult.builder()
                    .skipped(true).skipReason("业务门控：智能量裁仅放行行政案件嫌疑人笔录").build();
        }
        Set<String> coveredCore = allElements.stream()
                .filter(e -> e.getCoverStatus() >= 1)
                .map(AnalysisModels.ElementCheckItem::getParentCode)
                .collect(Collectors.toSet());
        List<String> missingCore = Stream.of("R01", "R02", "R03", "R04")
                .filter(code -> !coveredCore.contains(code))
                .toList();
        if (!missingCore.isEmpty()) {
            return AnalysisModels.SentencingResult.builder()
                    .skipped(true)
                    .skipReason("核心定案四要素（何人/何时/何地/何事）存在完全缺失：" + String.join(",", missingCore) + "，暂不具备量裁条件（0 GPU 消耗）")
                    .build();
        }

        try {
            LawSearchTrace trace = lawSearchService.search(ctx.getCaseReason() + " 行政处罚 拘留 罚款", List.of(), 5, false);
            String lawsText = trace.getResults().isEmpty() ? "未检索到现行有效法条（请先发布法规）" : formatRagLaws(trace.getResults());
            String missingStr = missingElements.isEmpty()
                    ? "无缺失要素"
                    : missingElements.stream().map(AnalysisModels.ElementCheckItem::getElementName).collect(Collectors.joining("、"));
            String userPrompt = promptManager.render("L2_SENTENCING", Map.of(
                    "missingElements", missingStr,
                    "ragTop5Laws", lawsText
            ));

            BailianPipelineLlmClient.LlmJsonResponse resp = llmClient.callJson(
                    "L2-B_SENTENCING", llmProps.getReasoningModel(), ctx.getCaseId(),
                    systemPrompt, userPrompt, true, 85
            );
            emitTrace(clientId, resp.metrics());

            String legalSource = resp.json().path("legalSource").asText("");
            LawCitationVerifyResult verified = lawCitationVerifier.verify(legalSource, trace.getResults());

            return AnalysisModels.SentencingResult.builder()
                    .skipped(false)
                    .caseSummary(resp.json().path("caseSummary").asText(""))
                    .completeness(resp.json().path("completeness").asText(""))
                    .suggestion(resp.json().path("suggestion").asText(""))
                    .legalSource(verified.isVerified() ? legalSource : "")
                    .verifiedLawId(verified.isVerified() ? verified.getParentId() : null)
                    .verifiedLawName(verified.isVerified() ? verified.getLawName() : null)
                    .verifiedArticleNo(verified.isVerified() ? verified.getArticleNo() : null)
                    .verifiedFullText(verified.isVerified() ? verified.getFullText() : null)
                    .build();
        } catch (Exception e) {
            log.warn("L2-B sentencing error: {}", e.getMessage());
            return AnalysisModels.SentencingResult.builder().skipped(true).skipReason("量裁异常降级: " + e.getMessage()).build();
        }
    }

    private List<AnalysisModels.SuggestionItem> runL3Suggestion(InquestContext ctx,
                                                                String systemPrompt,
                                                                List<AnalysisModels.ElementCheckItem> missingElements,
                                                                List<AnalysisModels.ConflictItem> conflicts,
                                                                List<AnalysisModels.FactCard> siblingCards,
                                                                String clientId) {
        try {
            String userPrompt = promptManager.render("L3_SUGGESTION", Map.of(
                    "missingElements", missingElements.isEmpty() ? "无" : objectMapper.writeValueAsString(missingElements),
                    "conflictsJson", conflicts.isEmpty() ? "无" : objectMapper.writeValueAsString(conflicts),
                    "sameCaseFactCards", siblingCards.isEmpty() ? "无" : objectMapper.writeValueAsString(siblingCards),
                    "historySuggestions", "无"
            ));
            BailianPipelineLlmClient.LlmJsonResponse resp = llmClient.callJson(
                    "L3-A_SUGGESTION", llmProps.getReasoningModel(), ctx.getCaseId(),
                    systemPrompt, userPrompt, false, 60
            );
            emitTrace(clientId, resp.metrics());

            List<AnalysisModels.SuggestionItem> list = new ArrayList<>();
            for (JsonNode n : resp.json().path("suggestions")) {
                list.add(AnalysisModels.SuggestionItem.builder()
                        .targetType(n.path("targetType").asText("GENERAL"))
                        .question(n.path("question").asText(""))
                        .reason(n.path("reason").asText(""))
                        .build());
            }
            return list;
        } catch (Exception e) {
            log.warn("L3-A suggestion error: {}", e.getMessage());
            return List.of();
        }
    }

    private AnalysisModels.AnalysisReportResult runL3Report(InquestContext ctx,
                                                            String systemPrompt,
                                                            W2Output w2,
                                                            List<AnalysisModels.ConflictItem> conflicts,
                                                            AnalysisModels.SentencingResult sentencing,
                                                            String clientId) {
        try {
            Map<String, Object> summaryCtx = Map.of(
                    "facts", w2.factCard() != null && w2.factCard().getFacts() != null ? w2.factCard().getFacts() : List.of(),
                    "conflicts", conflicts,
                    "sentencing", sentencing
            );
            String userPrompt = promptManager.render("L3_REPORT_CH3_CH7", Map.of(
                    "caseSummaryContext", objectMapper.writeValueAsString(summaryCtx)
            ));
            BailianPipelineLlmClient.LlmJsonResponse resp = llmClient.callJson(
                    "L3-B_REPORT", llmProps.getReasoningModel(), ctx.getCaseId(),
                    systemPrompt, userPrompt, false, 85
            );
            emitTrace(clientId, resp.metrics());

            String ch3 = resp.json().path("chapter3Timeline").asText("");
            String ch7 = resp.json().path("chapter7NextSteps").asText("");
            // 仅让模型生成第 3/7 章，其余 6 章由服务端程序直接拼装（省 70% 输出 Token）
            Map<String, Object> eightChapters = new LinkedHashMap<>();
            eightChapters.put("ch1_basicInfo", Map.of("caseNo", ctx.getCaseNo(), "caseName", ctx.getCaseName(), "personName", ctx.getPersonName()));
            eightChapters.put("ch2_elementMatrix", w2.elements());
            eightChapters.put("ch3_timelineNarrative", ch3);
            eightChapters.put("ch4_factCard", w2.factCard() == null ? List.of() : w2.factCard().getFacts());
            eightChapters.put("ch5_conflicts", conflicts);
            eightChapters.put("ch6_sentencing", sentencing);
            eightChapters.put("ch7_nextSteps", ch7);
            eightChapters.put("ch8_disclaimer", "本分析报告由 LexGuard AI 辅助生成，仅供办案民警参考，不作为法定裁判依据。");

            return AnalysisModels.AnalysisReportResult.builder()
                    .skipped(false)
                    .chapter3Timeline(ch3)
                    .chapter7NextSteps(ch7)
                    .fullEightChapters(eightChapters)
                    .build();
        } catch (Exception e) {
            log.warn("L3-B report error: {}", e.getMessage());
            return AnalysisModels.AnalysisReportResult.builder().skipped(true).build();
        }
    }

    public InquestContext loadAuthoritativeContext(String inquestId) {
        InquestInfoEntity inq = inquestMapper.selectById(inquestId);
        if (inq == null) {
            throw new BizException(404, "未找到审讯记录 inquestId=" + inquestId);
        }
        CaseInfoEntity ci = caseMapper.selectById(inq.getCaseId());
        PersonInfoEntity pi = personMapper.selectById(inq.getPersonId());
        if (ci == null || pi == null) {
            throw new BizException("核心三标识缺失（case/person 不完整），拒绝盲跑");
        }
        List<String> handlers;
        try {
            handlers = objectMapper.readValue(ci.getHandlerIds(), new TypeReference<>() {
            });
        } catch (Exception e) {
            handlers = List.of();
        }
        return InquestContext.builder()
                .inquestId(inq.getInquestId())
                .documentId(inq.getDocumentId())
                .caseId(ci.getCaseId())
                .caseNo(ci.getCaseNo())
                .caseName(ci.getCaseName())
                .caseType(ci.getCaseType())
                .caseReason(ci.getCaseReason())
                .recordType(inq.getRecordType())
                .personId(pi.getPersonId())
                .personName(pi.getPersonName())
                .personIdNo(pi.getIdNo())
                .personRole(pi.getPersonRole())
                .inquestNum(inq.getInquestNum() == null ? 1 : inq.getInquestNum())
                .orgId(ci.getOrgId())
                .orgName(ci.getOrgName())
                .orgPath(ci.getOrgPath())
                .handlerIds(handlers)
                .minor(ci.getIsMinor() != null && ci.getIsMinor() == 1)
                .build();
    }

    private List<String> loadRawHtmlSegmentsFromDb(String inquestId) {
        InquestInfoEntity inq = inquestMapper.selectById(inquestId);
        if (inq == null || inq.getRawHtmlJson() == null) {
            return List.of();
        }
        try {
            return objectMapper.readValue(inq.getRawHtmlJson(), new TypeReference<>() {
            });
        } catch (Exception e) {
            return List.of();
        }
    }

    private List<ElementDictEntity> loadApplicableElements(InquestContext ctx) {
        List<ElementDictEntity> all = elementDictMapper.selectList(new LambdaQueryWrapper<ElementDictEntity>()
                .orderByAsc(ElementDictEntity::getSortNo));
        return all.stream()
                .filter(e -> e.getRecordType() == null || e.getRecordType().isBlank() || e.getRecordType().equals(ctx.getRecordType()))
                .filter(e -> e.getCaseReason() == null || e.getCaseReason().isBlank() || e.getCaseReason().equals(ctx.getCaseReason()))
                .toList();
    }

    private String buildSharedSystemPrefix(InquestContext ctx, List<NoteQaVo> lines) {
        String notePlainLines = lines.stream()
                .map(l -> "[" + l.getQaId() + "] " + l.getPlainText())
                .collect(Collectors.joining("\n"));
        return promptManager.render("SYSTEM_SHARED_PREFIX", Map.of(
                "caseType", ctx.getCaseType(),
                "caseReason", ctx.getCaseReason(),
                "recordType", ctx.getRecordType(),
                "personName", ctx.getPersonName(),
                "personRole", ctx.getPersonRole(),
                "notePlainLines", notePlainLines
        ));
    }

    private AnalysisModels.QcItem toStrictQcItem(AcTypoEngine.StrictHit hit) {
        return AnalysisModels.QcItem.builder()
                .qaId(hit.getQaId())
                .checkType(0)
                .wrongText(hit.getWrongText())
                .suggestText(hit.getSuggestText())
                .reason(hit.getReason())
                .quote(hit.getWrongText())
                .startOffset(hit.getStartOffset())
                .endOffset(hit.getEndOffset())
                .locateFlg(1)
                .locateLevel("L0_AC_EXACT")
                .build();
    }

    private String formatRagLaws(List<LawSearchHit> hits) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < hits.size(); i++) {
            LawSearchHit h = hits.get(i);
            sb.append(i + 1).append(". 《").append(h.getLawName()).append("》（")
                    .append(h.getVersion()).append("，生效日期：").append(h.getEffectiveDate()).append("）")
                    .append(h.getArticleNo()).append("：\n")
                    .append(h.getFullText()).append("\n");
        }
        return sb.toString();
    }

    private void emitTrace(String clientId, AnalysisModels.LlmCallMetrics metrics) {
        if (clientId != null && metrics != null) {
            sseSessionManager.emit(clientId, "TRACE_LOG", metrics);
        }
    }
}
