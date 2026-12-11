package com.lexguard.mcp.tool;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.search.Hit;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lexguard.common.entity.CaseInfoEntity;
import com.lexguard.common.entity.PersonInfoEntity;
import com.lexguard.common.model.LexGuardConstants;
import com.lexguard.common.security.PoliceContextHolder;
import com.lexguard.common.security.PolicePrincipal;
import com.lexguard.common.util.PiiMaskUtil;
import com.lexguard.mcp.mapper.McpCaseMapper;
import com.lexguard.mcp.mapper.McpPersonMapper;
import com.lexguard.rag.model.LawSearchHit;
import com.lexguard.rag.model.LawSearchTrace;
import com.lexguard.rag.service.LawHybridSearchService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.neo4j.driver.Driver;
import org.neo4j.driver.Record;
import org.neo4j.driver.Session;
import org.neo4j.driver.Values;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 公安法制核心 MCP 工具集（4 个只读工具，全部由服务端 PoliceContextHolder 强控 ABAC 数据权限，严禁模型自填 orgId）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PoliceMcpTools {

    private final ElasticsearchClient esClient;
    private final Driver neo4jDriver;
    private final LawHybridSearchService lawHybridSearchService;
    private final McpCaseMapper caseMapper;
    private final McpPersonMapper personMapper;
    private final ObjectMapper objectMapper;

    @Tool(name = "searchCaseNotes",
            description = "按关键词检索当前办案民警有权限查看的审讯笔录原文行，可按 caseId 限定案件范围。返回命中的笔录ID、行号、被讯问人和原话内容。")
    public Map<String, Object> searchCaseNotes(
            @ToolParam(description = "要检索的案情关键词、人名、地点或金额表述") String keyword,
            @ToolParam(description = "可选案件ID（如 C001），不传则检索当前民警有权限的全部案件", required = false) String caseId) {
        PolicePrincipal principal = requirePrincipal();
        log.info("[MCP:searchCaseNotes] user={} org={} keyword={} caseId={}",
                principal.userId(), principal.orgId(), keyword, caseId);

        try {
            List<Query> filters = new ArrayList<>();
            filters.add(Query.of(q -> q.term(t -> t.field("valid_flg").value(1))));
            if (caseId != null && !caseId.isBlank()) {
                filters.add(Query.of(q -> q.term(t -> t.field("case_id").value(caseId.trim()))));
            }
            // 强制 ABAC 检索层前置下推（绝不依赖大模型传 orgId）
            if (principal.isCityAuditor()) {
                filters.add(Query.of(q -> q.prefix(p -> p.field("org_path").value(principal.auditOrgPrefix()))));
            } else {
                filters.add(Query.of(q -> q.term(t -> t.field("org_id").value(principal.orgId()))));
                filters.add(Query.of(q -> q.term(t -> t.field("handler_ids").value(principal.userId()))));
            }

            SearchResponse<JsonNode> resp = esClient.search(s -> s
                            .index(LexGuardConstants.ES_IDX_NOTE_QA)
                            .size(10)
                            .query(q -> q.bool(b -> {
                                if (keyword != null && !keyword.isBlank()) {
                                    b.must(m -> m.match(mt -> mt.field("plain_text").query(keyword.trim())));
                                }
                                b.filter(filters);
                                return b;
                            })),
                    JsonNode.class);

            List<Map<String, Object>> items = new ArrayList<>();
            for (Hit<JsonNode> hit : resp.hits().hits()) {
                JsonNode src = hit.source();
                if (src == null) {
                    continue;
                }
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("caseId", src.path("case_id").asText(""));
                row.put("documentId", src.path("document_id").asText(""));
                row.put("qaId", src.path("qa_id").asText(""));
                row.put("personName", src.path("person_name").asText(""));
                row.put("plainText", src.path("plain_text").asText(""));
                items.add(row);
            }
            return Map.of(
                    "authorizedUser", principal.userName() + "(" + principal.orgName() + ")",
                    "totalHits", items.size(),
                    "notes", items
            );
        } catch (Exception e) {
            log.error("[MCP:searchCaseNotes] failed: {}", e.getMessage());
            return Map.of("error", "笔录检索失败: " + e.getMessage(), "notes", List.of());
        }
    }

    @Tool(name = "queryPersonGraph",
            description = "查询指定涉案人员在案件关系图谱中的关联实体（同伙、地点、物品等）与原话出处，严格按民警 ABAC 权限过滤且自动脱敏证件号。")
    public Map<String, Object> queryPersonGraph(
            @ToolParam(description = "涉案人员姓名，如 张某、李明、张伟") String personName) {
        PolicePrincipal principal = requirePrincipal();
        log.info("[MCP:queryPersonGraph] user={} org={} personName={}",
                principal.userId(), principal.orgId(), personName);

        String cypher = principal.isCityAuditor()
                ? """
                  MATCH (a:Entity)-[r:REL]-(b:Entity)
                  WHERE a.name CONTAINS $name
                    AND r.org_path STARTS WITH $auditPrefix
                  RETURN a.name AS fromName, a.entity_type AS fromType, a.masked_id_no AS fromIdNo,
                         r.rel_type AS relType, b.name AS toName, b.entity_type AS toType,
                         r.case_id AS caseId, r.qa_id AS qaId, r.quote AS quote,
                         coalesce(r.suspect_same, false) AS suspectSame
                  LIMIT 25
                  """
                : """
                  MATCH (a:Entity)-[r:REL]-(b:Entity)
                  WHERE a.name CONTAINS $name
                    AND r.org_id = $orgId
                    AND $userId IN r.handler_ids
                  RETURN a.name AS fromName, a.entity_type AS fromType, a.masked_id_no AS fromIdNo,
                         r.rel_type AS relType, b.name AS toName, b.entity_type AS toType,
                         r.case_id AS caseId, r.qa_id AS qaId, r.quote AS quote,
                         coalesce(r.suspect_same, false) AS suspectSame
                  LIMIT 25
                  """;

        try (Session session = neo4jDriver.session()) {
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("name", personName == null ? "" : personName.trim());
            params.put("orgId", principal.orgId());
            params.put("userId", principal.userId());
            params.put("auditPrefix", principal.auditOrgPrefix() == null ? "" : principal.auditOrgPrefix());

            List<Map<String, Object>> edges = new ArrayList<>();
            for (Record rec : session.run(cypher, Values.value(params)).list()) {
                Map<String, Object> edge = new LinkedHashMap<>();
                edge.put("fromName", rec.get("fromName").asString(""));
                edge.put("fromType", rec.get("fromType").asString(""));
                edge.put("fromMaskedIdNo", rec.get("fromIdNo").asString(""));
                edge.put("relType", rec.get("relType").asString(""));
                edge.put("toName", rec.get("toName").asString(""));
                edge.put("toType", rec.get("toType").asString(""));
                edge.put("caseId", rec.get("caseId").asString(""));
                edge.put("qaId", rec.get("qaId").asString(""));
                edge.put("quote", rec.get("quote").asString(""));
                edge.put("suspectSame", rec.get("suspectSame").asBoolean(false));
                edges.add(edge);
            }
            return Map.of(
                    "authorizedUser", principal.userName() + "(" + principal.orgName() + ")",
                    "relationCount", edges.size(),
                    "relations", edges
            );
        } catch (Exception e) {
            log.error("[MCP:queryPersonGraph] failed: {}", e.getMessage());
            return Map.of("error", "关系图谱查询失败: " + e.getMessage(), "relations", List.of());
        }
    }

    @Tool(name = "searchActiveLaws",
            description = "检索现行有效权威法律法规条文（内置三重过期过滤、BM25+向量混合召回与精排，返回 Top-5 完整权威法条原文）。")
    public Map<String, Object> searchActiveLaws(
            @ToolParam(description = "法律问题、案由或法条检索词，如：为赌博提供条件赌资较大如何处罚") String query) {
        log.info("[MCP:searchActiveLaws] query={}", query);
        LawSearchTrace trace = lawHybridSearchService.search(query, List.of(), 5, true);
        List<Map<String, Object>> laws = new ArrayList<>();
        for (LawSearchHit hit : trace.getResults()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("parentId", hit.getParentId());
            row.put("lawName", hit.getLawName());
            row.put("version", hit.getVersion());
            row.put("articleNo", hit.getArticleNo());
            row.put("effectiveDate", hit.getEffectiveDate());
            row.put("fullText", hit.getFullText());
            row.put("rerankScore", hit.getRerankScore());
            laws.add(row);
        }
        return Map.of(
                "rewrittenQuery", trace.getRewrittenQuery(),
                "totalHits", laws.size(),
                "laws", laws
        );
    }

    @Tool(name = "queryPersonZoneStatus",
            description = "核查指定案件涉案人员的办案区入出区状态（在区/已出区/未入区），用于排查文书已出具但人员未入区等执法规范隐患。")
    public Map<String, Object> queryPersonZoneStatus(
            @ToolParam(description = "案件ID，如 C001") String caseId) {
        PolicePrincipal principal = requirePrincipal();
        log.info("[MCP:queryPersonZoneStatus] user={} org={} caseId={}",
                principal.userId(), principal.orgId(), caseId);

        CaseInfoEntity caseInfo = caseMapper.selectById(caseId);
        if (caseInfo == null) {
            return Map.of("found", false, "message", "未找到案件 " + caseId);
        }

        List<String> handlers = parseHandlerIds(caseInfo.getHandlerIds());
        if (!principal.canAccessCase(caseInfo.getOrgId(), caseInfo.getOrgPath(), handlers)) {
            log.warn("[ABAC_DENIED] user={} tried to access case={} owned by {}",
                    principal.userId(), caseId, caseInfo.getOrgId());
            return Map.of(
                    "authorized", false,
                    "message", "无权访问案件 " + caseId + "（ABAC 权限拦截：非本办案单位主办/协办民警或上级审核员）"
            );
        }

        List<PersonInfoEntity> persons = personMapper.selectList(new LambdaQueryWrapper<PersonInfoEntity>()
                .eq(PersonInfoEntity::getCaseId, caseId));
        List<Map<String, Object>> list = new ArrayList<>();
        for (PersonInfoEntity p : persons) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("personId", p.getPersonId());
            row.put("personName", p.getPersonName());
            row.put("maskedIdNo", PiiMaskUtil.maskIdNo(p.getIdNo()));
            row.put("personRole", p.getPersonRole());
            row.put("inZoneStatus", p.getInZoneStatus());
            row.put("inZoneStatusLabel", switch (p.getInZoneStatus() == null ? 0 : p.getInZoneStatus()) {
                case 1 -> "在办案区";
                case 2 -> "已出区";
                default -> "未入区（风险告警）";
            });
            row.put("entryTime", p.getEntryTime() == null ? "" : p.getEntryTime().toString());
            row.put("exitTime", p.getExitTime() == null ? "" : p.getExitTime().toString());
            list.add(row);
        }
        return Map.of(
                "authorized", true,
                "caseId", caseInfo.getCaseId(),
                "caseName", caseInfo.getCaseName(),
                "orgName", caseInfo.getOrgName(),
                "persons", list
        );
    }

    private PolicePrincipal requirePrincipal() {
        PolicePrincipal principal = PoliceContextHolder.getPrincipal();
        if (principal == null) {
            throw new SecurityException("未携带有效民警 JWT 身份凭证，拒绝访问涉密业务数据");
        }
        return principal;
    }

    private List<String> parseHandlerIds(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<>() {
            });
        } catch (Exception e) {
            return List.of();
        }
    }
}
