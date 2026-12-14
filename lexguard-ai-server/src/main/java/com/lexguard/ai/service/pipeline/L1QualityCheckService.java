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

@Slf4j
@Service
@RequiredArgsConstructor
public class L1QualityCheckService {

    private static final Pattern LAW_TRIGGER_PATTERN = Pattern.compile("法|条|罪|款|治安管理|刑法|拘留|罚款|判刑");

    private final PromptTemplateProvider promptManager;
    private final BailianPipelineLlmClient llmClient;
    private final AiServerProperties serverProps;
    private final RagInternalClient ragClient;
    private final EvidenceLocateService locateService;
    private final SseSessionManager sseSessionManager;
    private final ObjectMapper objectMapper;

    public record W2Output(List<AnalysisModels.ElementCheckItem> elements,
                           AnalysisModels.FactCard factCard,
                           boolean degraded) {
    }

    public boolean hasLawMention(List<NoteQaVo> lines) {
        return lines.stream().anyMatch(l -> LAW_TRIGGER_PATTERN.matcher(l.getPlainText()).find());
    }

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

    public List<AnalysisModels.QcItem> runW1TextNorm(InquestContext ctx,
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
                    "L1-W1_TEXT_NORM", serverProps.getLlm().getLightModel(), ctx.getCaseId(),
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

    public W2Output runW2ElementsAndFact(InquestContext ctx,
                                         List<NoteQaVo> lines,
                                         String systemPrompt,
                                         List<BizContractDtos.ElementDictDto> elementDict,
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
                    "L1-W2_ELEMENT_FACT", serverProps.getLlm().getReasoningModel(), ctx.getCaseId(),
                    systemPrompt, userPrompt, false, 60
            );
            emitTrace(clientId, resp.metrics());

            Map<String, BizContractDtos.ElementDictDto> dictByCode = elementDict.stream()
                    .collect(Collectors.toMap(BizContractDtos.ElementDictDto::getElementCode, e -> e, (a, b) -> a));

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

    public List<AnalysisModels.QcItem> runW3LawCheck(InquestContext ctx,
                                                     List<NoteQaVo> lines,
                                                     String systemPrompt,
                                                     String clientId) {
        try {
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

    private void emitTrace(String clientId, AnalysisModels.LlmCallMetrics metrics) {
        if (clientId != null && metrics != null) {
            sseSessionManager.emit(clientId, "TRACE_LOG", metrics);
        }
    }
}
