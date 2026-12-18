package com.lexguard.mcp.client;

import com.lexguard.common.api.ApiResponse;
import com.lexguard.common.dto.BizContractDtos;
import com.lexguard.common.dto.RagContractDtos;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.Map;

/**
 * {@code lexguard-mcp-server}（MCP 网关）纯薄下游 HTTP 转发客户端。
 * <p>
 * 架构边界与安全设计：
 * <ul>
 *   <li><b>纯转发零业务逻辑</b>：仅负责将 MCP 工具入参适配为内部契约请求，不访问任何数据库/ES/Neo4j，也不做业务拼接；</li>
 *   <li><b>涉密接口强制透传 JWT</b>：调用 {@code lexguard-biz-server}（业务中台）的 4 个业务查询方法均原样透传
 *       {@code Authorization: Bearer <rawJwt>}，由 {@code biz-server} 独立二次验签并执行全链路 ABAC 数据权限过滤与 PII 脱敏；</li>
 *   <li><b>公共法库免个人身份</b>：调用 {@code lexguard-rag-server}（法律检索服务）检索现行公开法律法规条文，无需传递民警个人 JWT。</li>
 * </ul>
 */
@Component
public class McpDownstreamClient {

    /** 指向 lexguard-biz-server（业务中台）的 RestClient（3s 建连 / 12s 读超时） */
    private final RestClient bizRestClient;
    /** 指向 lexguard-rag-server（法律检索服务）的 RestClient（3s 建连 / 20s 读超时） */
    private final RestClient ragRestClient;

    public McpDownstreamClient(@Qualifier("bizRestClient") RestClient bizRestClient,
                               @Qualifier("ragRestClient") RestClient ragRestClient) {
        this.bizRestClient = bizRestClient;
        this.ragRestClient = ragRestClient;
    }

    /**
     * 转发案件目录检索至 {@code biz-server}（{@code GET /internal/biz/cases/search}），透传民警 JWT 以按 ABAC 权限过滤可见案件。
     *
     * @param rawJwt  当前请求线程的原始民警 JWT
     * @param keyword 案件名称、案由、涉案人或编号关键词（可为空，空则返回全部有权案件）
     * @return 解包后的案件目录 Map，失败时包含 {@code error} 字段
     */
    public Map<String, Object> searchCases(String rawJwt, String keyword) {
        ApiResponse<Map<String, Object>> resp = bizRestClient.get()
                .uri(uriBuilder -> uriBuilder.path("/internal/biz/cases/search")
                        .queryParam("keyword", keyword == null ? "" : keyword.trim())
                        .build())
                .header(HttpHeaders.AUTHORIZATION, bearer(rawJwt))
                .retrieve()
                .body(new ParameterizedTypeReference<>() {
                });
        return unwrapMap(resp, "案件目录检索返回为空");
    }

    /**
     * 转发笔录全文检索至 {@code biz-server}（{@code POST /internal/biz/notes/search}），透传民警 JWT 执行实时案件与单位 ABAC 拦截。
     *
     * @param rawJwt  当前请求线程的原始民警 JWT
     * @param keyword 案情检索关键词（结合 {@code caseId} 可留空以拉取该案全部笔录）
     * @param caseId  可选案件 ID（传入时限定在单案范围内检索并执行权限核验）
     * @return 解包后的笔录命中列表与案件摘要 Map，失败时包含 {@code error} 字段
     */
    public Map<String, Object> searchCaseNotes(String rawJwt, String keyword, String caseId) {
        ApiResponse<Map<String, Object>> resp = bizRestClient.post()
                .uri("/internal/biz/notes/search")
                .header(HttpHeaders.AUTHORIZATION, bearer(rawJwt))
                .contentType(MediaType.APPLICATION_JSON)
                .body(BizContractDtos.NoteSearchRequest.builder().keyword(keyword).caseId(caseId).build())
                .retrieve()
                .body(new ParameterizedTypeReference<>() {
                });
        return unwrapMap(resp, "笔录检索返回为空");
    }

    /**
     * 转发涉案人员关系图谱查询至 {@code biz-server}（{@code GET /internal/biz/graph/person}），透传民警 JWT；
     * 业务中台将按 ABAC 过滤可见子图并自动脱敏证件号。
     *
     * @param rawJwt     当前请求线程的原始民警 JWT
     * @param personName 涉案人姓名
     * @return 解包后的实体关系及原话出处 Map，失败时包含 {@code error} 字段
     */
    public Map<String, Object> queryPersonGraph(String rawJwt, String personName) {
        ApiResponse<Map<String, Object>> resp = bizRestClient.get()
                .uri(uriBuilder -> uriBuilder.path("/internal/biz/graph/person")
                        .queryParam("personName", personName == null ? "" : personName.trim())
                        .build())
                .header(HttpHeaders.AUTHORIZATION, bearer(rawJwt))
                .retrieve()
                .body(new ParameterizedTypeReference<>() {
                });
        return unwrapMap(resp, "关系图谱查询返回为空");
    }

    /**
     * 转发涉案人员办案区入出区状态核查至 {@code biz-server}（{@code GET /internal/biz/cases/{caseId}/zone-status}），透传民警 JWT。
     *
     * @param rawJwt 当前请求线程的原始民警 JWT
     * @param caseId 案件 ID（如 {@code C001}）
     * @return 解包后的办案区在区/出区状态及异常提示 Map，失败时包含 {@code error} 字段
     */
    public Map<String, Object> queryPersonZoneStatus(String rawJwt, String caseId) {
        ApiResponse<Map<String, Object>> resp = bizRestClient.get()
                .uri("/internal/biz/cases/{caseId}/zone-status", caseId == null ? "" : caseId.trim())
                .header(HttpHeaders.AUTHORIZATION, bearer(rawJwt))
                .retrieve()
                .body(new ParameterizedTypeReference<>() {
                });
        return unwrapMap(resp, "办案区状态查询返回为空");
    }

    /**
     * 快捷重载：不限定具体法典与条号，直接按案情或法律问题检索现行有效法条。
     */
    public RagContractDtos.LawSearchTraceDto searchActiveLaws(String query, int topK) {
        return searchActiveLaws(query, topK, null, null);
    }

    /**
     * 转发现行有效法律法规混合检索至 {@code rag-server}（{@code POST /internal/rag/search}）。
     * <p>
     * 关键参数说明：
     * <ul>
     *   <li>{@code enableRewrite(false)}：MCP 工具场景下，上游 {@code ai-server} 大模型已经根据对话上下文组织好了结构化检索词
     *       （及可选 {@code targetLawName}/{@code targetArticleNo}），关闭 {@code rag-server} 侧二次 LLM 改写可明显降低首字延迟并避免偏题；</li>
     *   <li>{@code targetLawName}/{@code targetArticleNo}：非空时触发法律检索服务 Self-Query 法典范围过滤与精确条号直查。</li>
     * </ul>
     *
     * @param query           法律问题、案由或法条查询词
     * @param topK            返回高相关法条数量上限
     * @param targetLawName   可选规范法典名（不含书名号，如 {@code 刑事诉讼法}）
     * @param targetArticleNo 可选规范中文条号（如 {@code 第二百九十二条}）
     * @return {@code rag-server} 返回的全链路检索追踪与命中结果；若响应为空则返回安全的空结果对象避免上游空指针
     */
    public RagContractDtos.LawSearchTraceDto searchActiveLaws(String query,
                                                              int topK,
                                                              String targetLawName,
                                                              String targetArticleNo) {
        ApiResponse<RagContractDtos.LawSearchTraceDto> resp = ragRestClient.post()
                .uri("/internal/rag/search")
                .contentType(MediaType.APPLICATION_JSON)
                .body(RagContractDtos.RagSearchRequest.builder()
                        .query(query)
                        .recentHistory(List.of())
                        .topK(topK)
                        .enableRewrite(false)
                        .targetLawName(targetLawName)
                        .targetArticleNo(targetArticleNo)
                        .build())
                .retrieve()
                .body(new ParameterizedTypeReference<>() {
                });
        // 下游空返回时构造结构完整的空 Trace 兜底，避免 PoliceMcpTools 裁剪结果时出现 NullPointerException
        if (resp == null || resp.data() == null) {
            return RagContractDtos.LawSearchTraceDto.builder()
                    .rawQuery(query)
                    .rewrittenQuery(query)
                    .results(List.of())
                    .build();
        }
        return resp.data();
    }

    /**
     * 幂等规范化 {@code Authorization} 请求头值：空串返回空，未带 {@code "Bearer "} 前缀时自动补全。
     */
    private String bearer(String rawJwt) {
        if (rawJwt == null || rawJwt.isBlank()) {
            return "";
        }
        return rawJwt.startsWith("Bearer ") ? rawJwt : "Bearer " + rawJwt;
    }

    /**
     * 解包 {@code biz-server} 统一响应 {@link ApiResponse}：
     * 下游空响应或非 200 状态码（如 403 ABAC 拦截、404 案件不存在）不抛异常，
     * 而是转为包含 {@code error} 键的结构化 Map 交回大模型，使 Agent 能如实向民警说明失败或拦截原因。
     */
    private Map<String, Object> unwrapMap(ApiResponse<Map<String, Object>> resp, String emptyMsg) {
        if (resp == null) {
            return Map.of("error", emptyMsg);
        }
        if (resp.code() != 200) {
            return Map.of("error", resp.message() == null ? emptyMsg : resp.message());
        }
        return resp.data() == null ? Map.of() : resp.data();
    }
}
