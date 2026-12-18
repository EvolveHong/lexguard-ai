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

/**
 * L2 深度推理层服务（开启思考模式 {@code enableThinking=true}，复用共享静态 {@code systemPrompt} 保 Prefix Cache）。
 *
 * <p>包含两条并行深度推理分支：
 * <ul>
 *   <li><b>L2-A 供述矛盾发现（{@link #runL2Conflict}）</b>：综合当前笔录与同案他方事实卡，排查笔录内部前后矛盾及跨人员供述冲突，并对当前笔录侧证据执行三级重定位；</li>
 *   <li><b>L2-B 行政案件智能量裁（{@link #runL2Sentencing}）</b>：内置三重零 GPU 硬短路门禁（手动/完结触发 → 行政案件+嫌疑人 → 核心定案四要素 {@code R01~R04} 无缺失），
 *       通过门禁后检索 {@code rag-server} 现行行政处罚法条推理量裁，并对引用法条执行 {@code rag-server} 反查 {@code law_id} 防编造校验。</li>
 * </ul>
 */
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

    /**
     * 执行 L2-A 深度供述矛盾发现（开启深度思考，115s 超时）。
     *
     * <p>由 {@link com.lexguard.ai.service.FourLayerOrchestrator} 在深度推理阶段异步调用。
     * <p>将同案其他笔录的 {@code siblingCards} 精简为「文档 ID + 人员/角色 + 结构化事实列表」注入 {@code userPrompt}；
     * 若无同案他方笔录，则引导模型专注排查本份笔录内部的时间、金额、行为细节前后自相矛盾。
     * 检出的每条矛盾对 A 侧（及同篇内部矛盾的 B 侧）同步执行 {@link EvidenceLocateService#locate} 三级重定位，确保前端双侧联动高亮。
     */
    public List<AnalysisModels.ConflictItem> runL2Conflict(InquestContext ctx,
                                                           List<NoteQaVo> lines,
                                                           String systemPrompt,
                                                           List<AnalysisModels.FactCard> siblingCards,
                                                           String clientId) {
        try {
            // 仅把同案他方笔录的结构化 facts 注入 userPrompt，既提供跨笔录比对视角又避免全篇他方原文撑爆上下文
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
                String rawDocIdB = n.path("docIdB").asText("");
                String docIdB = rawDocIdB.isBlank() ? ctx.getDocumentId() : rawDocIdB;
                String rawQaIdB = n.path("qaIdB").asText("");
                String quoteB = n.path("quoteB").asText("");

                // 对当前笔录（A 侧）引文执行三级重定位与 qaId 纠偏
                EvidenceLocateService.LocateResult locA = locateService.locate(n.path("qaIdA").asText(""), quoteA, lines);

                // 当 B 侧同属本份笔录（笔录内部前后矛盾，如 QA_02 供“3万” vs QA_04 供“5万”）时，同样执行三级重定位以支持双侧同时高亮
                boolean sameDocB = ctx.getDocumentId() != null && ctx.getDocumentId().equals(docIdB);
                String finalQaIdB = rawQaIdB;
                int startOffsetB = 0;
                int endOffsetB = 0;
                int locateFlgB = 0;
                if (sameDocB && !quoteB.isBlank()) {
                    EvidenceLocateService.LocateResult locB = locateService.locate(rawQaIdB, quoteB, lines);
                    if (locB.locateFlg() == 1) {
                        finalQaIdB = locB.qaId();
                        startOffsetB = locB.startOffset();
                        endOffsetB = locB.endOffset();
                        locateFlgB = 1;
                    }
                }

                out.add(AnalysisModels.ConflictItem.builder()
                        .subType(n.path("subType").asText("L-05"))
                        .riskLevel(n.path("riskLevel").asInt(2))
                        .summary(n.path("summary").asText(""))
                        .qaIdA(locA.qaId())
                        .quoteA(quoteA)
                        .startOffsetA(locA.startOffset())
                        .endOffsetA(locA.endOffset())
                        .locateFlgA(locA.locateFlg())
                        .docIdB(docIdB)
                        .qaIdB(finalQaIdB)
                        .quoteB(quoteB)
                        .startOffsetB(startOffsetB)
                        .endOffsetB(endOffsetB)
                        .locateFlgB(locateFlgB)
                        .build());
            }
            return out;
        } catch (Exception e) {
            log.warn("L2-A conflict error: {}", e.getMessage());
            return List.of();
        }
    }

    /**
     * 执行 L2-B 行政案件智能量裁建议（开启深度思考，85s 超时；内置三重零 GPU 短路门禁与 {@code rag-server} 3 级法条反查校验）。
     *
     * <p>由 {@link com.lexguard.ai.service.FourLayerOrchestrator} 在深度推理阶段异步调用。
     * <p>法条依据：先检索现行行政处罚法条，模型输出后再用 {@code ragClient.verifyCitation} 反查其引用是否真实存在，防止编造法条。
     *
     * <p>三重前置硬门禁（任意一条不满足即 0 GPU 直接短路返回 {@code skipped=true}）：
     * <ol>
     *   <li><b>触发时机门禁</b>：仅手动分析或结束审讯（{@code manualOrFinish=true}）放行，自动保存不触发；</li>
     *   <li><b>业务对象门禁</b>：仅放行「行政案件」且被讯问人角色为「嫌疑人」的笔录；</li>
     *   <li><b>R01~R04 核心定案四要素短路门禁</b>：校验 L1 产出的 {@code allElements} 中，
     *       {@code R01(何人)}、{@code R02(何时)}、{@code R03(何地)}、{@code R04(何事)} 四大类父编码是否均至少有一项覆盖（{@code coverStatus >= 1}）；
     *       只要任一核心定案要素完全缺失，直接短路跳过，防止事实不全时大模型强行瞎量裁且零 GPU 浪费。</li>
     * </ol>
     */
    public AnalysisModels.SentencingResult runL2Sentencing(InquestContext ctx,
                                                           String systemPrompt,
                                                           boolean manualOrFinish,
                                                           List<AnalysisModels.ElementCheckItem> allElements,
                                                           List<AnalysisModels.ElementCheckItem> missingElements,
                                                           String clientId) {
        // 门禁 1：自动保存不触发重型量裁推理
        if (!manualOrFinish) {
            return AnalysisModels.SentencingResult.builder().skipped(true).skipReason("自动保存不触发智能量裁").build();
        }
        // 门禁 2：业务合规边界，仅允许行政案件嫌疑人笔录进入量裁
        if (!"行政案件".equals(ctx.getCaseType()) || !"嫌疑人".equals(ctx.getPersonRole())) {
            return AnalysisModels.SentencingResult.builder()
                    .skipped(true).skipReason("业务门控：智能量裁仅放行行政案件嫌疑人笔录").build();
        }
        // 门禁 3：R01(何人)/R02(何时)/R03(何地)/R04(何事) 四要素完整性硬短路门禁（0 GPU 消耗）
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
            // 检索 rag-server 现行有效行政处罚法条 Top-5，约束大模型只能基于检索法源给出拘留/罚款幅度建议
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

            // 通过 rag-server 反向核验模型引用法条的真实性与 law_id（parentId），校验失败则记录观测日志并剥离法源字段防幻觉编造
            String legalSource = resp.json().path("legalSource").asText("");
            RagContractDtos.LawCitationVerifyDto verified = ragClient.verifyCitation(legalSource, hits);
            if (!verified.isVerified()) {
                log.warn("[L2-B_SENTENCING] Citation verify failed: legalSource='{}' reason={} candidates={}",
                        legalSource, verified.getReason(),
                        hits.stream().map(h -> h.getParentId() + "(" + h.getLawName() + h.getArticleNo() + ")").toList());
            }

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

    /** 将单次 LLM 调用的耗时、Token 及 Prefix Cache 命中指标推送到前端 {@code TRACE_LOG} 面板 */
    private void emitTrace(String clientId, AnalysisModels.LlmCallMetrics metrics) {
        if (clientId != null && metrics != null) {
            sseSessionManager.emit(clientId, "TRACE_LOG", metrics);
        }
    }
}
