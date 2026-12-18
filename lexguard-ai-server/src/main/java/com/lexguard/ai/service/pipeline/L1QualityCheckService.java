package com.lexguard.ai.service.pipeline;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lexguard.ai.client.BailianPipelineLlmClient;
import com.lexguard.ai.client.RagInternalClient;
import com.lexguard.ai.infrastructure.config.AiServerProperties;
import com.lexguard.ai.model.AnalysisModels;
import com.lexguard.ai.service.AcTypoEngine;
import com.lexguard.ai.service.EvidenceLocateService;
import com.lexguard.ai.service.SseSessionManager;
import com.lexguard.common.dto.BizContractDtos;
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
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * L1 实时质检层服务（在 {@link com.lexguard.ai.service.FourLayerOrchestrator} 中以 W1/W2/W3 三路并行执行）。
 *
 * <p>三路工作节点均复用同一份静态 {@code systemPrompt} 以命中大模型 Prefix Caching，同时把动态规则/字典/法条放在 {@code userPrompt}：
 * <ul>
 *   <li><b>W1 文本规范与语境错词审查（{@link #runW1TextNorm}）</b>：轻模型低延迟审查，仅注入 L0 AC 引擎粗筛命中的少量语境规则，并经三级重定位校准坐标；</li>
 *   <li><b>W2 六要素核查 + 事实卡提取（{@link #runW2ElementsAndFact}）</b>：单次推理模型调用同时产出六要素覆盖矩阵与结构化 {@code FactCard}（facts/entities/relations），作为后续图谱构建与 L2 深度推理的基座；</li>
 *   <li><b>W3 涉法表述合规核查（{@link #runW3LawCheck}）</b>：先由 {@link #LAW_TRIGGER_PATTERN} 正则粗筛零开销按需触发，再经 {@code rag-server} 检索现行有效 Top-5 法条并<b>反查校验 {@code law_id} 防大模型编造法条</b>。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class L1QualityCheckService {

    /**
     * W3 涉法合规核查前置触发正则：
     * 仅当笔录内容中明确出现法律、条文、罪名或处罚措施等关键词时才放行 W3，未涉及法律引用的普通笔录直接跳过以节省算力。
     */
    private static final Pattern LAW_TRIGGER_PATTERN = Pattern.compile("法|条|罪|款|治安管理|刑法|拘留|罚款|判刑");

    private final PromptTemplateProvider promptManager;
    private final BailianPipelineLlmClient llmClient;
    private final AiServerProperties serverProps;
    private final RagInternalClient ragClient;
    private final EvidenceLocateService locateService;
    private final SseSessionManager sseSessionManager;
    private final ObjectMapper objectMapper;

    /**
     * W2 节点组合输出（同时承载六要素覆盖项、全案事实卡以及是否发生异常降级标记）。
     */
    public record W2Output(List<AnalysisModels.ElementCheckItem> elements,
                           AnalysisModels.FactCard factCard,
                           boolean degraded) {
    }

    /**
     * 轻量正则判断笔录是否提及法律条文或处罚表述，决定是否触发 W3 涉法合规检查。
     */
    public boolean hasLawMention(List<NoteQaVo> lines) {
        return lines.stream().anyMatch(l -> LAW_TRIGGER_PATTERN.matcher(l.getPlainText()).find());
    }

    /**
     * 将 L0 AC 自动机 {@code STRICT} 轨道命中的确定性红线硬错字直接封装为 {@link AnalysisModels.QcItem}
     *（{@code checkType=0}、{@code locateFlg=1}、{@code locateLevel=L0_AC_EXACT}）；
     * 指纹与 resultId 统一由 {@code AnalysisResultStore.filterAndEnrichL0Items} 按“第几次出现”口径赋值。
     */
    public AnalysisModels.QcItem toStrictQcItem(AcTypoEngine.StrictHit hit) {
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

    /**
     * 执行 L1-W1 文本规范与语境错词审查（轻模型，28s 超时，关闭思考模式）。
     *
     * <p>Prefix Cache 保护策略：静态上下文与笔录全文在 {@code systemPrompt} 中原样复用；
     * 仅将 L0 AC 引擎粗筛命中的少数 {@code contextRules} 拼入 {@code W1_TEXT_NORM} 的 {@code userPrompt} 末尾。
     * 返回的每条问题均交由 {@link EvidenceLocateService} 做三级重定位校准起止偏移。
     */
    public List<AnalysisModels.QcItem> runW1TextNorm(InquestContext ctx,
                                                     List<NoteQaVo> lines,
                                                     String systemPrompt,
                                                     List<AcTypoEngine.ContextualRuleHit> contextRules,
                                                     String clientId) {
        try {
            // 仅拼接本篇实际命中的语境规则，既精准引导模型复核又避免长词表污染上下文
            String rulesText = contextRules.isEmpty()
                    ? "无特殊额外命中规则"
                    : contextRules.stream()
                    .map(r -> "- 命中词「" + r.getTriggerWord() + "」建议规范为「" + r.getSuggestWord() + "」：" + r.getRuleDesc())
                    .collect(Collectors.joining("\n"));
            String userPrompt = promptManager.render("W1_TEXT_NORM", Map.of("triggeredContextRules", rulesText));

            BailianPipelineLlmClient.LlmJsonResponse resp = llmClient.callJson(
                    "L1-W1_TEXT_NORM", serverProps.getLlm().getLightModel(), ctx.getCaseId(),
                    systemPrompt, userPrompt, false, 28
            );
            emitTrace(clientId, resp.metrics());

            List<AnalysisModels.QcItem> out = new ArrayList<>();
            for (JsonNode node : resp.json().path("items")) {
                String wrong = node.path("wrongText").asText("");
                String quote = node.path("quote").asText(wrong);
                // 优先以具体错误词 wrongText 精确定位高亮区间，缺失时回退整句引文 quote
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

    /**
     * 执行 L1-W2 六要素覆盖核查 + 结构化事实卡提取（推理模型，60s 超时，关闭思考模式）。
     *
     * <p>通过单次结构化输出同时提取：
     * <ol>
     *   <li>六要素覆盖项 {@code elements}（关联字典父级分类与是否必填元数据，并对每条证据引文执行三级重定位）；</li>
     *   <li>结构化事实卡 {@code FactCard}（含关键事实条目 {@code facts}、实体 {@code entities}、关系 {@code relations}
     *       及数据权限边界 {@code orgId/orgPath/handlerIds}），供 Neo4j 图谱异步重建与 L2 跨笔录比对复用。</li>
     * </ol>
     * 异常时返回 {@code degraded=true} 且 {@code factCard=null}，触发编排器安全跳过依赖事实卡的深度推理层。
     */
    public W2Output runW2ElementsAndFact(InquestContext ctx,
                                         List<NoteQaVo> lines,
                                         String systemPrompt,
                                         List<BizContractDtos.ElementDictDto> elementDict,
                                         String clientId) {
        try {
            // 仅向 userPrompt 传入核心字典字段，减少无用 Token 开销
            String dictJson = objectMapper.writeValueAsString(elementDict.stream().map(e -> Map.of(
                    "elementCode", e.getElementCode(),
                    "parentCode", e.getParentCode(),
                    "parentName", e.getParentName(),
                    "elementName", e.getElementName(),
                    "isRequired", e.getIsRequired()
            )).toList());
            String userPrompt = promptManager.render("W2_ELEMENT_AND_FACT", Map.of("elementDictJson", dictJson));

            BailianPipelineLlmClient.LlmJsonResponse resp = llmClient.callJson(
                    "L1-W2_ELEMENT_FACT", serverProps.getLlm().getReasoningModel(), ctx.getCaseId(),
                    systemPrompt, userPrompt, false, 60
            );
            emitTrace(clientId, resp.metrics());

            Map<String, BizContractDtos.ElementDictDto> dictByCode = elementDict.stream()
                    .collect(Collectors.toMap(BizContractDtos.ElementDictDto::getElementCode, e -> e, (a, b) -> a));

            // 1. 解析六要素覆盖状态，反补权威字典元信息（parentCode/isRequired 等）并重定位引文证据
            List<AnalysisModels.ElementCheckItem> elements = new ArrayList<>();
            for (JsonNode n : resp.json().path("elements")) {
                String code = n.path("elementCode").asText("");
                BizContractDtos.ElementDictDto meta = dictByCode.get(code);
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

            // 2. 解析结构化事实条目、涉案实体与实体关系三元组，组装全案 FactCard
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

    /**
     * 执行 L1-W3 涉法表述合规核查（条件触发：需先过 {@link #hasLawMention} 正则，推理模型，60s 超时）。
     *
     * <p>核心防幻觉机制（{@code rag-server} 反查 {@code law_id} 防编造）：
     * <ol>
     *   <li>提取案由与最多前 3 行命中涉法正则的问答文本拼接检索词，调用 {@code rag-server} 拉取 Top-5 现行有效法条；</li>
     *   <li>将权威法条注入 {@code W3_LAW_CHECK} 让模型闭卷核对笔录中的涉法引用是否错误或适用失效条款；</li>
     *   <li>模型返回的每条 {@code legalSource} 必须调用 {@code ragClient.verifyCitation} 向 {@code rag-server} 反向核验，
     *       仅核验通过时才透出 {@code legalSource / verifiedLawId / verifiedLawName / verifiedArticleNo}，
     *       未通过则强制置空剥离，杜绝编造法条编号或张冠李戴。</li>
     * </ol>
     */
    public List<AnalysisModels.QcItem> runW3LawCheck(InquestContext ctx,
                                                     List<NoteQaVo> lines,
                                                     String systemPrompt,
                                                     String clientId) {
        try {
            // 拼装精准检索词：案由 + 最多前 3 条涉法问答行，避免 query 过长稀释 RAG 召回精度
            String lawQuery = ctx.getCaseReason() + " " + lines.stream()
                    .map(NoteQaVo::getPlainText)
                    .filter(t -> LAW_TRIGGER_PATTERN.matcher(t).find())
                    .limit(3)
                    .collect(Collectors.joining(" "));
            RagContractDtos.LawSearchTraceDto trace = ragClient.search(lawQuery, List.of(), 5, false);
            if (trace.getResults() == null || trace.getResults().isEmpty()) {
                return List.of();
            }
            String lawsText = InquestContextLoader.formatRagLaws(trace.getResults());
            String userPrompt = promptManager.render("W3_LAW_CHECK", Map.of("ragTop5Laws", lawsText));

            BailianPipelineLlmClient.LlmJsonResponse resp = llmClient.callJson(
                    "L1-W3_LAW_CHECK", serverProps.getLlm().getReasoningModel(), ctx.getCaseId(),
                    systemPrompt, userPrompt, false, 60
            );
            emitTrace(clientId, resp.metrics());

            List<AnalysisModels.QcItem> out = new ArrayList<>();
            for (JsonNode n : resp.json().path("items")) {
                String wrong = n.path("wrongText").asText("");
                String quote = n.path("quote").asText(wrong);
                String legalSource = n.path("legalSource").asText("");
                // 通过 rag-server 反查校验法条真伪与 law_id（parentId），未通过校验一律剥离法条溯源字段防编造
                RagContractDtos.LawCitationVerifyDto verified = ragClient.verifyCitation(legalSource, trace.getResults());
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

    /** 将单次 LLM 调用的耗时、Token 及 Prefix Cache 命中观测指标实时推送到前端 {@code TRACE_LOG} 面板 */
    private void emitTrace(String clientId, AnalysisModels.LlmCallMetrics metrics) {
        if (clientId != null && metrics != null) {
            sseSessionManager.emit(clientId, "TRACE_LOG", metrics);
        }
    }
}
