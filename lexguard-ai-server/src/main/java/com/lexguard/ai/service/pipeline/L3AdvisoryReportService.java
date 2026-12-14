package com.lexguard.ai.service.pipeline;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lexguard.ai.client.BailianPipelineLlmClient;
import com.lexguard.ai.infrastructure.config.AiServerProperties;
import com.lexguard.ai.model.AnalysisModels;
import com.lexguard.ai.service.SseSessionManager;
import com.lexguard.common.model.InquestContext;
import com.lexguard.common.prompt.PromptTemplateProvider;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Slf4j
@Service
@RequiredArgsConstructor
public class L3AdvisoryReportService {

    private final PromptTemplateProvider promptManager;
    private final BailianPipelineLlmClient llmClient;
    private final AiServerProperties serverProps;
    private final SseSessionManager sseSessionManager;
    private final ObjectMapper objectMapper;

    public List<AnalysisModels.SuggestionItem> runL3Suggestion(InquestContext ctx,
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
                    "L3-A_SUGGESTION", serverProps.getLlm().getReasoningModel(), ctx.getCaseId(),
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

    public AnalysisModels.AnalysisReportResult runL3Report(InquestContext ctx,
                                                           String systemPrompt,
                                                           L1QualityCheckService.W2Output w2,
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
                    "L3-B_REPORT", serverProps.getLlm().getReasoningModel(), ctx.getCaseId(),
                    systemPrompt, userPrompt, false, 85
            );
            emitTrace(clientId, resp.metrics());

            String ch3 = resp.json().path("chapter3Timeline").asText("");
            String ch7 = resp.json().path("chapter7NextSteps").asText("");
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

    private void emitTrace(String clientId, AnalysisModels.LlmCallMetrics metrics) {
        if (clientId != null && metrics != null) {
            sseSessionManager.emit(clientId, "TRACE_LOG", metrics);
        }
    }
}
