package com.lexguard.ai.client;

import com.lexguard.common.api.ApiResponse;
import com.lexguard.common.dto.RagContractDtos;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.List;

/**
 * 【平面一：微服务内部 RPC 客户端】供 8081 Workflow / Eval 确定性调用 rag-server (8084)：
 * 检索法条、反查校验 law_id、以及统一调用 8084 独占的 text-embedding-v4 向量化接口。
 */
@Slf4j
@Component
public class RagInternalClient {

    private final RestClient ragRestClient;

    public RagInternalClient(@Qualifier("ragRestClient") RestClient ragRestClient) {
        this.ragRestClient = ragRestClient;
    }

    public RagContractDtos.LawSearchTraceDto search(String query, List<String> recentHistory, int topK, boolean enableRewrite) {
        try {
            ApiResponse<RagContractDtos.LawSearchTraceDto> resp = ragRestClient.post()
                    .uri("/internal/rag/search")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(RagContractDtos.RagSearchRequest.builder()
                            .query(query)
                            .recentHistory(recentHistory == null ? List.of() : recentHistory)
                            .topK(topK)
                            .enableRewrite(enableRewrite)
                            .build())
                    .retrieve()
                    .body(new ParameterizedTypeReference<>() {
                    });
            if (resp != null && resp.data() != null) {
                return resp.data();
            }
        } catch (Exception e) {
            log.warn("RAG internal search failed: {}", e.getMessage());
        }
        return RagContractDtos.LawSearchTraceDto.builder()
                .rawQuery(query)
                .rewrittenQuery(query)
                .results(List.of())
                .build();
    }

    public RagContractDtos.LawCitationVerifyDto verifyCitation(String legalSource, List<RagContractDtos.LawSearchHitDto> candidates) {
        try {
            ApiResponse<RagContractDtos.LawCitationVerifyDto> resp = ragRestClient.post()
                    .uri("/internal/rag/verify")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(RagContractDtos.RagVerifyRequest.builder()
                            .legalSource(legalSource)
                            .candidates(candidates)
                            .build())
                    .retrieve()
                    .body(new ParameterizedTypeReference<>() {
                    });
            if (resp != null && resp.data() != null) {
                return resp.data();
            }
        } catch (Exception e) {
            log.warn("RAG internal verify failed: {}", e.getMessage());
        }
        return RagContractDtos.LawCitationVerifyDto.builder().verified(false).reason("RAG_UNAVAILABLE").build();
    }

    public List<Float> embed(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        List<List<Float>> batch = embedBatch(List.of(text));
        return batch.isEmpty() ? List.of() : batch.getFirst();
    }

    public List<List<Float>> embedBatch(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return List.of();
        }
        try {
            ApiResponse<RagContractDtos.RagEmbedResponse> resp = ragRestClient.post()
                    .uri("/internal/rag/embed")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(RagContractDtos.RagEmbedRequest.builder().texts(texts).build())
                    .retrieve()
                    .body(new ParameterizedTypeReference<>() {
                    });
            if (resp != null && resp.data() != null && resp.data().getVectors() != null) {
                return resp.data().getVectors();
            }
        } catch (Exception e) {
            log.debug("RAG internal embed failed (caller may fallback to MD5): {}", e.getMessage());
        }
        return List.of();
    }
}
