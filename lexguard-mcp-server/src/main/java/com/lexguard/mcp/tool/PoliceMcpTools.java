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

    @Tool(name = "searchCaseNotes",
            description = "按关键词检索当前办案民警有权限查看的审讯笔录原文行，可按 caseId 限定案件范围。返回命中的笔录ID、行号、被讯问人和原话内容。")
    public Map<String, Object> searchCaseNotes(
            @ToolParam(description = "要检索的案情关键词、人名、地点或金额表述") String keyword,
            @ToolParam(description = "可选案件ID（如 C001），不传则检索当前民警有权限的全部案件", required = false) String caseId) {
        PolicePrincipal principal = requirePrincipal();
        log.info("[MCP-GW:searchCaseNotes] user={} org={} keyword={} caseId={}",
                principal.userId(), principal.orgId(), keyword, caseId);
        try {
            return downstreamClient.searchCaseNotes(PoliceContextHolder.getRawJwt(), keyword, caseId);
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
            description = "检索现行有效权威法律法规条文（内置三重过期过滤、BM25+向量混合召回与精排，返回 Top-5 完整权威法条原文）。")
    public Map<String, Object> searchActiveLaws(
            @ToolParam(description = "法律问题、案由或法条检索词，如：为赌博提供条件赌资较大如何处罚") String query) {
        log.info("[MCP-GW:searchActiveLaws] query={}", query);
        try {
            RagContractDtos.LawSearchTraceDto trace = downstreamClient.searchActiveLaws(query, 5);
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
            return Map.of(
                    "rewrittenQuery", trace.getRewrittenQuery() == null ? query : trace.getRewrittenQuery(),
                    "totalHits", laws.size(),
                    "laws", laws
            );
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
