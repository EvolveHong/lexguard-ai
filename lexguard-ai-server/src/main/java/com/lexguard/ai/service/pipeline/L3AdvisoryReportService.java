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

/**
 * L3 审讯决策辅助与 8 章综合分析报告层（复用共享静态 {@code systemPrompt} 保 Prefix Cache，关闭思考模式控延迟）。
 *
 * <p>包含两条并行输出分支：
 * <ul>
 *   <li><b>L3-A 针对性追问建议（{@link #runL3Suggestion}）</b>：汇总 L1 缺失要素、L2 检出矛盾与同案他方事实卡，为民警生成下一轮审讯突破口话术；</li>
 *   <li><b>L3-B 8 章综合分析报告（{@link #runL3Report}）</b>：采用「程序确定性拼装 + LLM 仅撰写叙事章节」的降幻觉设计——
 *       仅由大模型生成第 3 章（案发时间线）与第 7 章（后续侦查建议），其余 6 章直接用 L1/L2 已校验的结构化权威数据确定性拼装，
 *       既大幅节省输出 Token 与延迟，又防止模型篡改案号、要素覆盖状态或法条依据。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class L3AdvisoryReportService {

    private final PromptTemplateProvider promptManager;
    private final BailianPipelineLlmClient llmClient;
    private final AiServerProperties serverProps;
    private final SseSessionManager sseSessionManager;
    private final ObjectMapper objectMapper;

    /**
     * 执行 L3-A 智能追问建议生成（推理模型非思考模式，60s 超时）。
     *
     * <p>将上游缺失的法定要素、发现的供述矛盾及同案他方事实卡拼装进 {@code L3_SUGGESTION} userPrompt，
     * 输出带目标类型（补要素/核矛盾/交叉印证）、建议问句与发问理由的结构化追问清单。
     */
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

    /**
     * 执行 L3-B 8 章审讯综合分析报告生成（仅手动/完结触发，推理模型非思考模式，85s 超时）。
     *
     * <p>混合拼装策略：大模型仅需聚焦生成 {@code chapter3Timeline}（案发时间线叙事）和 {@code chapter7NextSteps}（下一步侦查取证方向）；
     * Ch1(基础信息)、Ch2(六要素矩阵)、Ch4(结构化事实卡)、Ch5(矛盾清单)、Ch6(量裁建议)、Ch8(法定免责声明) 全部由代码使用权威结构化对象确定性装配。
     */
    public AnalysisModels.AnalysisReportResult runL3Report(InquestContext ctx,
                                                           String systemPrompt,
                                                           L1QualityCheckService.W2Output w2,
                                                           List<AnalysisModels.ConflictItem> conflicts,
                                                           AnalysisModels.SentencingResult sentencing,
                                                           String clientId) {
        try {
            // 仅将已校验的事实、矛盾与量裁摘要送入模型生成叙事性章节（Ch3 + Ch7）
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
            // 按法定报告章节顺序（LinkedHashMap）装配完整 8 章结构，确保结构化数据 0 篡改、0 幻觉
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

    /** 将单次 LLM 调用的耗时、Token 及 Prefix Cache 命中指标推送到前端 {@code TRACE_LOG} 面板 */
    private void emitTrace(String clientId, AnalysisModels.LlmCallMetrics metrics) {
        if (clientId != null && metrics != null) {
            sseSessionManager.emit(clientId, "TRACE_LOG", metrics);
        }
    }
}
