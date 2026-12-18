package com.lexguard.mcp.tool;

import com.lexguard.common.dto.RagContractDtos;
import com.lexguard.common.security.PoliceContextHolder;
import com.lexguard.common.security.PolicePrincipal;
import com.lexguard.mcp.client.McpDownstreamClient;
import lombok.NonNull;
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
 * 警务纯薄层 MCP 工具集（严格 0 数据库、0 ES、0 Neo4j、0 AI 模型）。
 * <p>
 * 架构定位与核心设计不变式：
 * <ul>
 *   <li><b>对外契约</b>：通过 Spring AI {@code @Tool} 暴露 5 个标准化警务工具——4 个涉密业务工具
 *       （{@link #searchCases}、{@link #searchCaseNotes}、{@link #queryPersonGraph}、{@link #queryPersonZoneStatus}）
 *       及 1 个现行法律法规检索工具（{@link #searchActiveLaws}）；</li>
 *   <li><b>身份防伪与 JWT 透传</b>：所有涉密工具均先经 {@link #requirePrincipal()} 强校验当前请求线程已通过 JWT 验签，
 *       再从 {@link PoliceContextHolder#getRawJwt()} 原样透传给 {@code biz-server}（业务中台）执行统一 ABAC 过滤与脱敏，
 *       绝不信任大模型入参中的任何身份声明；</li>
 *   <li><b>优雅降级与 Token 裁剪</b>：下游网络/超时异常在工具层捕获并转为结构化 {@code error} 返回给大模型说明，
 *       不直接中断 Agent 推理流；法条检索结果会裁剪掉调试排序字段以降低上下文 Token 消耗。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PoliceMcpTools {

    /** 下游纯 HTTP 转发客户端（单向调用业务中台 biz-server 与法律检索服务 rag-server） */
    private final McpDownstreamClient downstreamClient;

    /**
     * 工具 1（涉密业务）：检索当前登录民警有权访问的案件目录，用于将自然语言案件名称解析为精确 {@code caseId}。
     */
    @Tool(name = "searchCases",
            description = "按案件名称、案由、地点、涉案人姓名或编号检索当前登录民警有权限访问的案件目录，返回准确的 caseId、案名、案由与办案单位（不传 keyword 则列出当前有权访问的全部案件）。当用户提及案件名称但未给出明确案件编号时，应优先调用本工具解析真实 caseId。")
    public Map<String, Object> searchCases(
            @ToolParam(description = "可选：案件名称、地点、案由、涉案人姓名或编号关键词；留空则返回当前有权限访问的全部案件列表", required = false) String keyword) {
        // 1. 强校验当前线程具备有效民警身份（无有效 JWT 直接抛 SecurityException 拒绝）
        PolicePrincipal principal = requirePrincipal();
        log.info("[MCP-GW:searchCases] user={} org={} keyword={}",
                principal.userId(), principal.orgId(), keyword);
        try {
            // 2. 原样透传原始 JWT 至 biz-server，由业务中台按 ABAC 过滤返回当前民警可见的案件目录
            return downstreamClient.searchCases(PoliceContextHolder.getRawJwt(), keyword == null ? "" : keyword);
        } catch (Exception e) {
            // 3. 下游不可用时返回可读降级载荷，避免异常直接打断上游 LLM 多步工具调用链
            log.warn("[MCP-GW:searchCases] downstream error: {}", e.getMessage());
            return Map.of("error", "案件目录检索服务暂不可用: " + e.getMessage(), "cases", List.of());
        }
    }

    /**
     * 工具 2（涉密业务）：按关键词和/或 {@code caseId} 检索当前民警有权查看的审讯笔录原文行与案情摘要。
     */
    @Tool(name = "searchCaseNotes",
            description = "检索当前办案民警有权限查看的审讯笔录原文行与案件基础信息。可按 caseId 查看指定案件全部笔录（keyword 留空），或结合 keyword 精准定位特定供述；传入无权访问的 caseId 时返回 ABAC 拦截。")
    public Map<String, Object> searchCaseNotes(
            @ToolParam(description = "可选：要检索的案情关键词、人名、地点或金额表述；若需查看指定案件的完整笔录原文与案情概览可留空并传入 caseId", required = false) String keyword,
            @ToolParam(description = "可选：案件编号（如 C001）；传入时执行实时 ABAC 权限校验并限定在该案件范围内检索，不传则按当前权限范围做全局关键词检索", required = false) String caseId) {
        // 1. 强校验民警身份并记录工具调用审计日志
        PolicePrincipal principal = requirePrincipal();
        log.info("[MCP-GW:searchCaseNotes] user={} org={} keyword={} caseId={}",
                principal.userId(), principal.orgId(), keyword, caseId);
        try {
            // 2. 透传 JWT 至 biz-server 执行 ES 笔录检索与案件级实时 ABAC 校验
            return downstreamClient.searchCaseNotes(PoliceContextHolder.getRawJwt(), keyword == null ? "" : keyword, caseId);
        } catch (Exception e) {
            log.warn("[MCP-GW:searchCaseNotes] downstream error: {}", e.getMessage());
            return Map.of("error", "笔录检索服务暂不可用: " + e.getMessage(), "notes", List.of());
        }
    }

    /**
     * 工具 3（涉密业务）：查询指定涉案人员在案件关系图谱中的关联实体及笔录原话出处（{@code biz-server} 侧执行 ABAC 过滤与证件号脱敏）。
     */
    @Tool(name = "queryPersonGraph",
            description = "查询指定涉案人员在案件关系图谱中的关联实体（同伙、地点、物品等）与原话出处，严格按民警 ABAC 权限过滤且自动脱敏证件号。")
    public Map<String, Object> queryPersonGraph(
            @ToolParam(description = "涉案人员姓名，如 张某、李明、张伟") String personName) {
        // 1. 强校验民警身份并记录图谱查询审计日志
        PolicePrincipal principal = requirePrincipal();
        log.info("[MCP-GW:queryPersonGraph] user={} org={} personName={}",
                principal.userId(), principal.orgId(), personName);
        try {
            // 2. 透传 JWT 至 biz-server 查询 Neo4j 权限内子图并返回脱敏后的关系证据链
            return downstreamClient.queryPersonGraph(PoliceContextHolder.getRawJwt(), personName);
        } catch (Exception e) {
            log.warn("[MCP-GW:queryPersonGraph] downstream error: {}", e.getMessage());
            return Map.of("error", "关系图谱服务暂不可用: " + e.getMessage(), "relations", List.of());
        }
    }

    /**
     * 工具 4（涉密业务）：核查指定案件涉案人员办案区入出区状态，用于排查执法规范性隐患。
     */
    @Tool(name = "queryPersonZoneStatus",
            description = "核查指定案件涉案人员的办案区入出区状态（在区/已出区/未入区），用于排查文书已出具但人员未入区等执法规范隐患。")
    public Map<String, Object> queryPersonZoneStatus(
            @ToolParam(description = "案件ID，如 C001") String caseId) {
        // 1. 强校验民警身份并记录办案区状态查询审计日志
        PolicePrincipal principal = requirePrincipal();
        log.info("[MCP-GW:queryPersonZoneStatus] user={} org={} caseId={}",
                principal.userId(), principal.orgId(), caseId);
        try {
            // 2. 透传 JWT 至 biz-server 校验案件权限并返回办案区入出区实时状态
            return downstreamClient.queryPersonZoneStatus(PoliceContextHolder.getRawJwt(), caseId);
        } catch (Exception e) {
            log.warn("[MCP-GW:queryPersonZoneStatus] downstream error: {}", e.getMessage());
            return Map.of("error", "办案区状态查询服务暂不可用: " + e.getMessage());
        }
    }

    /**
     * 工具 5（公共权威知识库）：检索现行有效法律法规条文（无个人涉密数据，不强制校验民警 JWT）。
     * <p>
     * 透传策略：将可选的 {@code lawName} / {@code articleNo} 交给 {@code rag-server} 触发 Self-Query 精确过滤；
     * 返回前裁剪掉内部调试排序字段，同时原样透出 {@code queryType} 与 {@code filterNote}（如某法典未收录提示），
     * 防止上游大模型在未命中时凭记忆编造法条。
     */
    @Tool(name = "searchActiveLaws",
            description = "检索现行有效权威法律法规条文（内置三重过期过滤、Self-Query 法典范围对齐与精确条号直查、BM25+向量混合召回与精排，返回 Top-5 完整权威法条原文）。")
    public Map<String, Object> searchActiveLaws(
            @ToolParam(description = "法律问题、案由或法条检索词，如：为赌博提供条件赌资较大如何处罚；或：刑事诉讼法第二百九十二条") String query,
            @ToolParam(description = "可选：仅当民警明确查询某部特定法律条文时填写规范法名（不含书名号，如 刑事诉讼法、刑法、治安管理处罚法）；普通案情检索留空", required = false) String lawName,
            @ToolParam(description = "可选：仅当民警明确查询具体条号时填写规范中文条号（如 第二百九十二条、第一百三十三条之一）；普通案情检索留空", required = false) String articleNo) {
        log.info("[MCP-GW:searchActiveLaws] query={} lawName={} articleNo={}", query, lawName, articleNo);
        try {
            // 1. 转发 rag-server 执行现行有效法条 Top-5 检索（含 Self-Query 法典与精确条号约束）
            RagContractDtos.LawSearchTraceDto trace = downstreamClient.searchActiveLaws(query, 5, lawName, articleNo);
            // 2. 裁剪掉仅用于工程调试的召回中间排名字段，构造对大模型友好的精简法条列表
            List<Map<String, Object>> laws = createLaws(trace);
            // 3. 组装响应载荷：保留 queryType 与 filterNote 等关键决策信号，帮助大模型准确判断是否缺库或精确直查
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

    /**
     * 将法律检索服务返回的完整 {@link RagContractDtos.LawSearchHitDto} 裁剪为高信噪比精简结构。
     * <p>
     * 为什么需要裁剪：去除 {@code bm25Rank}、{@code knnRank}、{@code rrfScore}、{@code lawCode} 等内部检索工程调试字段，
     * 仅保留法名、版本、条号、生效日期、权威全文与精排分，既节省 LLM 上下文窗口 Token，也减少噪声干扰引用准确性。
     */
    private static @NonNull List<Map<String, Object>> createLaws(RagContractDtos.LawSearchTraceDto trace) {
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
        return laws;
    }

    /**
     * 涉密业务工具的统一入口守卫：强制要求当前线程存在经 {@code JwtPoliceAuthFilter} 验签写入的权威民警主体。
     * 防止绕过令牌直接通过 MCP 端点调用涉密工具。
     */
    private PolicePrincipal requirePrincipal() {
        PolicePrincipal principal = PoliceContextHolder.getPrincipal();
        if (principal == null) {
            throw new SecurityException("未携带有效民警 JWT 身份凭证，拒绝访问涉密业务数据");
        }
        return principal;
    }
}
