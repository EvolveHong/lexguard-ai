package com.lexguard.mcp.tool;

import com.lexguard.common.dto.RagContractDtos;
import com.lexguard.common.security.PoliceContextHolder;
import com.lexguard.common.security.PolicePrincipal;
import com.lexguard.mcp.client.McpDownstreamClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 纯薄层 MCP 工具集（0 数据库、0 ES、0 Neo4j、0 AI 模型）：
 * 仅负责暴露标准 @Tool Schema、校验并透传当前民警 JWT、记录工具调用审计、裁剪对 LLM 友好的精简返回；
 * 全部真实业务查询、ABAC 数据权限过滤与脱敏由 biz-server (8083) 与 rag-server (8084) 唯一收口执行。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PoliceMcpTools {

    private final McpDownstreamClient downstreamClient;

    @Tool(name = "searchCases",
            description = "按案件名称、案由、地点、涉案人姓名或编号检索当前登录民警有权限访问的案件目录，返回准确的 caseId、案名、案由与办案单位（不传 keyword 则列出当前有权访问的全部案件）。当用户提及案件名称但未给出明确案件编号时，应优先调用本工具解析真实 caseId。")
    public Map<String, Object> searchCases(
            @ToolParam(description = "可选：案件名称、地点、案由、涉案人姓名或编号关键词；留空则返回当前有权限访问的全部案件列表", required = false) String keyword) {
        PolicePrincipal principal = requirePrincipal();
        log.info("[MCP-GW:searchCases] user={} org={} keyword={}",
                principal.userId(), principal.orgId(), keyword);
        try {
            return downstreamClient.searchCases(PoliceContextHolder.getRawJwt(), keyword == null ? "" : keyword);
        } catch (Exception e) {
            log.warn("[MCP-GW:searchCases] downstream error: {}", e.getMessage());
            return Map.of("error", "案件目录检索服务暂不可用: " + e.getMessage(), "cases", List.of());
        }
    }

    @Tool(name = "searchCaseNotes",
            description = "检索当前办案民警有权限查看的审讯笔录原文行与案件基础信息。可按 caseId 查看指定案件全部笔录（keyword 留空），或结合 keyword 精准定位特定供述；传入无权访问的 caseId 时返回 ABAC 拦截。")
    public Map<String, Object> searchCaseNotes(
            @ToolParam(description = "可选：要检索的案情关键词、人名、地点或金额表述；若需查看指定案件的完整笔录原文与案情概览可留空并传入 caseId", required = false) String keyword,
            @ToolParam(description = "可选：案件编号（如 C001）；传入时执行实时 ABAC 权限校验并限定在该案件范围内检索，不传则按当前权限范围做全局关键词检索", required = false) String caseId) {
        PolicePrincipal principal = requirePrincipal();
        log.info("[MCP-GW:searchCaseNotes] user={} org={} keyword={} caseId={}",
                principal.userId(), principal.orgId(), keyword, caseId);
        try {
            return downstreamClient.searchCaseNotes(PoliceContextHolder.getRawJwt(), keyword == null ? "" : keyword, caseId);
        } catch (Exception e) {
            log.warn("[MCP-GW:searchCaseNotes] downstream error: {}", e.getMessage());
            return Map.of("error", "笔录检索服务暂不可用: " + e.getMessage(), "notes", List.of());
        }
    }

    @Tool(name = "queryPersonGraph",
            description = "查询指定涉案人员在案件关系图谱中的关联实体（同伙、地点、物品等）与原话出处，严格按民警 ABAC 权限过滤且自动脱敏证件号。")
    public Map<String, Object> queryPersonGraph(
            @ToolParam(description = "涉案人员姓名，如 张某、李明、张伟") String personName) {
        PolicePrincipal principal = requirePrincipal();
        log.info("[MCP-GW:queryPersonGraph] user={} org={} personName={}",
                principal.userId(), principal.orgId(), personName);
        try {
            return downstreamClient.queryPersonGraph(PoliceContextHolder.getRawJwt(), personName);
        } catch (Exception e) {
            log.warn("[MCP-GW:queryPersonGraph] downstream error: {}", e.getMessage());
            return Map.of("error", "关系图谱服务暂不可用: " + e.getMessage(), "relations", List.of());
        }
    }

    @Tool(name = "queryPersonZoneStatus",
            description = "核查指定案件涉案人员的办案区入出区状态（在区/已出区/未入区），用于排查文书已出具但人员未入区等执法规范隐患。")
    public Map<String, Object> queryPersonZoneStatus(
            @ToolParam(description = "案件ID，如 C001") String caseId) {
        PolicePrincipal principal = requirePrincipal();
        log.info("[MCP-GW:queryPersonZoneStatus] user={} org={} caseId={}",
                principal.userId(), principal.orgId(), caseId);
        try {
            return downstreamClient.queryPersonZoneStatus(PoliceContextHolder.getRawJwt(), caseId);
        } catch (Exception e) {
            log.warn("[MCP-GW:queryPersonZoneStatus] downstream error: {}", e.getMessage());
            return Map.of("error", "办案区状态查询服务暂不可用: " + e.getMessage());
        }
    }

    @Tool(name = "searchActiveLaws",
            description = "检索现行有效权威法律法规条文（内置三重过期过滤、Self-Query 法典范围对齐与精确条号直查、BM25+向量混合召回与精排，返回 Top-5 完整权威法条原文）。")
    public Map<String, Object> searchActiveLaws(
            @ToolParam(description = "法律问题、案由或法条检索词，如：为赌博提供条件赌资较大如何处罚；或：刑事诉讼法第二百九十二条") String query,
            @ToolParam(description = "可选：仅当民警明确查询某部特定法律条文时填写规范法名（不含书名号，如 刑事诉讼法、刑法、治安管理处罚法）；普通案情检索留空", required = false) String lawName,
            @ToolParam(description = "可选：仅当民警明确查询具体条号时填写规范中文条号（如 第二百九十二条、第一百三十三条之一）；普通案情检索留空", required = false) String articleNo) {
        log.info("[MCP-GW:searchActiveLaws] query={} lawName={} articleNo={}", query, lawName, articleNo);
        try {
            RagContractDtos.LawSearchTraceDto trace = downstreamClient.searchActiveLaws(query, 5, lawName, articleNo);
            List<Map<String, Object>> laws = new ArrayList<>();
            if (trace.getResults() != null) {
                // 裁剪掉 bm25Rank / rrfScore 等机器调试字段，向大模型返回最精炼权威法条节省 Token
                for (RagContractDtos.LawSearchHitDto hit : trace.getResults()) {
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
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("rewrittenQuery", trace.getRewrittenQuery() == null ? query : trace.getRewrittenQuery());
            if (trace.getQueryType() != null && !trace.getQueryType().isBlank()) {
                payload.put("queryType", trace.getQueryType());
            }
            if (trace.getFilterNote() != null && !trace.getFilterNote().isBlank()) {
                payload.put("filterNote", trace.getFilterNote());
            }
            payload.put("totalHits", laws.size());
            payload.put("laws", laws);
            return payload;
        } catch (Exception e) {
            log.warn("[MCP-GW:searchActiveLaws] downstream error: {}", e.getMessage());
            return Map.of("error", "法条检索服务暂不可用: " + e.getMessage(), "laws", List.of());
        }
    }

    private PolicePrincipal requirePrincipal() {
        PolicePrincipal principal = PoliceContextHolder.getPrincipal();
        if (principal == null) {
            throw new SecurityException("未携带有效民警 JWT 身份凭证，拒绝访问涉密业务数据");
        }
        return principal;
    }
}
