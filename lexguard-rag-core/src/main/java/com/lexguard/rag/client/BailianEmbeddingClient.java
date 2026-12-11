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
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * 阿里云百炼 text-embedding-v4 客户端（OpenAI 兼容接口，MRL 1024 维，自动按 10 条分批防接口限额）。
 */
@Component
public class BailianEmbeddingClient {

    private static final int MAX_BATCH_SIZE = 10;

    private final LexGuardLlmProperties props;
    private final RestClient restClient;

    public BailianEmbeddingClient(LexGuardLlmProperties props) {
        this.props = props;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(5));
        factory.setReadTimeout(Duration.ofSeconds(20));
        this.restClient = RestClient.builder().requestFactory(factory).build();
    }

    public List<Float> embed(String text) {
        List<List<Float>> res = embedBatch(List.of(text));
        return res.isEmpty() ? List.of() : res.getFirst();
    }

    public List<List<Float>> embedBatch(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return List.of();
        }
        String url = trimSlash(props.getBaseUrl()) + "/embeddings";
        List<List<Float>> allVectors = new ArrayList<>(texts.size());

        for (int start = 0; start < texts.size(); start += MAX_BATCH_SIZE) {
            int end = Math.min(start + MAX_BATCH_SIZE, texts.size());
            List<String> batch = texts.subList(start, end);
            Map<String, Object> body = Map.of(
                    "model", props.getEmbeddingModel(),
                    "input", batch,
                    "dimensions", props.getEmbeddingDimensions()
            );
            JsonNode root = restClient.post()
                    .uri(url)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + props.getApiKey())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .body(JsonNode.class);

            if (root == null || !root.has("data") || !root.get("data").isArray()) {
                throw new IllegalStateException("Unexpected embedding response from Bailian: " + root);
            }
            List<JsonNode> items = new ArrayList<>();
            root.get("data").forEach(items::add);
            items.sort(Comparator.comparingInt(n -> n.path("index").asInt()));

            for (JsonNode item : items) {
                List<Float> vec = new ArrayList<>(props.getEmbeddingDimensions());
                for (JsonNode val : item.path("embedding")) {
                    vec.add((float) val.asDouble());
                }
                allVectors.add(vec);
            }
        }
        return allVectors;
    }

    public static double cosineSimilarity(List<Float> a, List<Float> b) {
        if (a == null || b == null || a.isEmpty() || a.size() != b.size()) {
            return 0.0;
        }
        double dot = 0.0, normA = 0.0, normB = 0.0;
        for (int i = 0; i < a.size(); i++) {
            double va = a.get(i);
            double vb = b.get(i);
            dot += va * vb;
            normA += va * va;
            normB += vb * vb;
        }
        double denom = Math.sqrt(normA) * Math.sqrt(normB);
        return denom == 0.0 ? 0.0 : dot / denom;
    }

    private String trimSlash(String url) {
        return url != null && url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
}
