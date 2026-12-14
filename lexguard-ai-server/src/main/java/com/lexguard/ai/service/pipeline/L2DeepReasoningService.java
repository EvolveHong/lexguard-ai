package com.lexguard.ai.service.pipeline;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lexguard.ai.client.BailianPipelineLlmClient;
import com.lexguard.ai.client.RagInternalClient;
import com.lexguard.ai.infrastructure.config.AiServerProperties;
import com.lexguard.ai.model.AnalysisModels;
import com.lexguard.ai.service.EvidenceLocateService;
import com.lexguard.ai.service.SseSessionManager;
import com.lexguard.common.dto.RagContractDtos;
import com.lexguard.common.model.InquestContext;
import com.lexguard.common.model.NoteQaVo;
import com.lexguard.common.prompt.PromptTemplateProvider;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@Slf4j
@Service
@RequiredArgsConstructor
public class L2DeepReasoningService {

    private final PromptTemplateProvider promptManager;
    private final BailianPipelineLlmClient llmClient;
    private final AiServerProperties serverProps;
    private final RagInternalClient ragClient;
    private final EvidenceLocateService locateService;
    private final SseSessionManager sseSessionManager;
    private final ObjectMapper objectMapper;

    public List<AnalysisModels.ConflictItem> runL2Conflict(InquestContext ctx,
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
                    "L2-A_CONFLICT", serverProps.getLlm().getReasoningModel(), ctx.getCaseId(),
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

    public AnalysisModels.SentencingResult runL2Sentencing(InquestContext ctx,
                                                           String systemPrompt,
                                                           boolean manualOrFinish,
                                                           List<AnalysisModels.ElementCheckItem> allElements,
                                                           List<AnalysisModels.ElementCheckItem> missingElements,
                                                           String clientId) {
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
            RagContractDtos.LawSearchTraceDto trace = ragClient.search(ctx.getCaseReason() + " 行政处罚 拘留 罚款", List.of(), 5, false);
            List<RagContractDtos.LawSearchHitDto> hits = trace.getResults() == null ? List.of() : trace.getResults();
            String lawsText = hits.isEmpty() ? "未检索到现行有效法条（请先发布法规）" : InquestContextLoader.formatRagLaws(hits);
            String missingStr = missingElements.isEmpty()
                    ? "无缺失要素"
                    : missingElements.stream().map(AnalysisModels.ElementCheckItem::getElementName).collect(Collectors.joining("、"));
            String userPrompt = promptManager.render("L2_SENTENCING", Map.of(
                    "missingElements", missingStr,
                    "ragTop5Laws", lawsText
            ));

            BailianPipelineLlmClient.LlmJsonResponse resp = llmClient.callJson(
                    "L2-B_SENTENCING", serverProps.getLlm().getReasoningModel(), ctx.getCaseId(),
                    systemPrompt, userPrompt, true, 85
            );
            emitTrace(clientId, resp.metrics());

            String legalSource = resp.json().path("legalSource").asText("");
            RagContractDtos.LawCitationVerifyDto verified = ragClient.verifyCitation(legalSource, hits);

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

    private void emitTrace(String clientId, AnalysisModels.LlmCallMetrics metrics) {
        if (clientId != null && metrics != null) {
            sseSessionManager.emit(clientId, "TRACE_LOG", metrics);
        }
    }
}
