package com.lexguard.rag.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lexguard.rag.config.LexGuardLlmProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 基于 qwen-flash（关思考）的法律检索 Query Rewrite 客户端：
 * 结合近 3 轮对话消除指代并转为规范法言法语检索词；3.5s 超时自动降级回原始问题。
 */
@Slf4j
@Component
public class BailianQueryRewriteClient {

    private final LexGuardLlmProperties props;
    private final RestClient restClient;
    private final ObjectMapper objectMapper;

    public BailianQueryRewriteClient(LexGuardLlmProperties props, ObjectMapper objectMapper) {
        this.props = props;
        this.objectMapper = objectMapper;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(3));
        factory.setReadTimeout(Duration.ofMillis(4500));
        this.restClient = RestClient.builder().requestFactory(factory).build();
    }

    public record RewriteResult(String rewrittenQuery, List<String> keywords) {
    }

    public RewriteResult rewrite(String rawQuery, List<String> recentTurns) {
        if (rawQuery == null || rawQuery.isBlank()) {
            return new RewriteResult("", List.of());
        }
        if (props.getApiKey() == null || props.getApiKey().isBlank()) {
            return new RewriteResult(rawQuery, List.of());
        }
        try {
            String historyText = (recentTurns == null || recentTurns.isEmpty())
                    ? "无"
                    : String.join("\n", recentTurns);

            String prompt = """
                    你是公安法制检索改写专家。请结合近几轮对话历史，将民警当前提问消除指代（如“他这种情况”“从犯呢”）并改写为规范的法言法语检索词，用于 BM25 与向量混合检索。
                    严格只返回纯 JSON，不要输出任何额外说明或 Markdown 代码块：
                    {"rewrittenQuery":"改写后的完整法条检索问句","keywords":["核心法律关键词1","核心法律关键词2"]}

                    [近3轮对话]
                    %s
                    [民警当前提问]
                    %s
                    """.formatted(historyText, rawQuery);

            String url = trimSlash(props.getBaseUrl()) + "/chat/completions";
            Map<String, Object> body = Map.of(
                    "model", props.getLightModel(),
                    "enable_thinking", false,
                    "temperature", 0.1,
                    "max_tokens", 200,
                    "messages", List.of(Map.of("role", "user", "content", prompt))
            );

            JsonNode root = restClient.post()
                    .uri(url)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + props.getApiKey())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .body(JsonNode.class);

            String content = root == null ? "" : root.path("choices").path(0).path("message").path("content").asText("");
            String cleaned = stripCodeFence(content);
            JsonNode parsed = objectMapper.readTree(cleaned);
            String rewritten = parsed.path("rewrittenQuery").asText(rawQuery);
            List<String> keywords = new ArrayList<>();
            if (parsed.has("keywords") && parsed.get("keywords").isArray()) {
                parsed.get("keywords").forEach(k -> keywords.add(k.asText()));
            }
            return new RewriteResult(rewritten.isBlank() ? rawQuery : rewritten, keywords);
        } catch (Exception e) {
            log.warn("Query rewrite fallback to rawQuery due to: {}", e.getMessage());
            return new RewriteResult(rawQuery, List.of());
        }
    }

    private String stripCodeFence(String s) {
        if (s == null) {
            return "";
        }
        String trimmed = s.trim();
        if (trimmed.startsWith("```")) {
            int nl = trimmed.indexOf('\n');
            if (nl > 0) {
                trimmed = trimmed.substring(nl + 1);
            }
            if (trimmed.endsWith("```")) {
                trimmed = trimmed.substring(0, trimmed.length() - 3);
            }
        }
        return trimmed.trim();
    }

    private String trimSlash(String url) {
        return url != null && url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
}
