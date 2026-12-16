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
 * 纯薄 MCP 协议网关下游转发客户端（单向调用 biz-server 8083 与 rag-server 8084，原样透传民警 JWT）。
 */
@Component
public class McpDownstreamClient {

    private final RestClient bizRestClient;
    private final RestClient ragRestClient;

    public McpDownstreamClient(@Qualifier("bizRestClient") RestClient bizRestClient,
                               @Qualifier("ragRestClient") RestClient ragRestClient) {
        this.bizRestClient = bizRestClient;
        this.ragRestClient = ragRestClient;
    }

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

    public Map<String, Object> queryPersonZoneStatus(String rawJwt, String caseId) {
        ApiResponse<Map<String, Object>> resp = bizRestClient.get()
                .uri("/internal/biz/cases/{caseId}/zone-status", caseId == null ? "" : caseId.trim())
                .header(HttpHeaders.AUTHORIZATION, bearer(rawJwt))
                .retrieve()
                .body(new ParameterizedTypeReference<>() {
                });
        return unwrapMap(resp, "办案区状态查询返回为空");
    }

    public RagContractDtos.LawSearchTraceDto searchActiveLaws(String query, int topK) {
        return searchActiveLaws(query, topK, null, null);
    }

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
        if (resp == null || resp.data() == null) {
            return RagContractDtos.LawSearchTraceDto.builder()
                    .rawQuery(query)
                    .rewrittenQuery(query)
                    .results(List.of())
                    .build();
        }
        return resp.data();
    }

    private String bearer(String rawJwt) {
        if (rawJwt == null || rawJwt.isBlank()) {
            return "";
        }
        return rawJwt.startsWith("Bearer ") ? rawJwt : "Bearer " + rawJwt;
    }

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
