package com.lexguard.rag.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.lexguard.rag.config.LexGuardLlmProperties;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 阿里云百炼 qwen3-rerank 精排客户端（DashScope 原生 Rerank 接口）。
 * 超时或异常时由调用方优雅降级为 RRF 排序，不阻断主链路。
 */
@Component
public class BailianRerankerClient {

    private final LexGuardLlmProperties props;
    private final RestClient restClient;

    public BailianRerankerClient(LexGuardLlmProperties props) {
        this.props = props;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(4));
        factory.setReadTimeout(Duration.ofSeconds(12));
        this.restClient = RestClient.builder().requestFactory(factory).build();
    }

    public record RerankItem(int index, double relevanceScore) {
    }

    public List<RerankItem> rerank(String query, List<String> documents, int topN, String instruct) {
        if (documents == null || documents.isEmpty()) {
            return List.of();
        }
        Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("return_documents", false);
        parameters.put("top_n", Math.min(topN, documents.size()));
        if (instruct != null && !instruct.isBlank()) {
            parameters.put("instruct", instruct.trim());
        }
        Map<String, Object> body = Map.of(
                "model", props.getRerankModel(),
                "input", Map.of(
                        "query", query,
                        "documents", documents
                ),
                "parameters", parameters
        );

        JsonNode root = restClient.post()
                .uri(props.rerankEndpoint())
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + props.getApiKey())
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .body(JsonNode.class);

        List<RerankItem> results = new ArrayList<>();
        if (root != null && root.has("output") && root.get("output").has("results")) {
            for (JsonNode item : root.get("output").get("results")) {
                results.add(new RerankItem(
                        item.path("index").asInt(),
                        item.path("relevance_score").asDouble()
                ));
            }
        }
        return results;
    }
}
