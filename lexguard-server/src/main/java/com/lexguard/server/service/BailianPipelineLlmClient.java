package com.lexguard.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lexguard.rag.config.LexGuardLlmProperties;
import com.lexguard.server.model.AnalysisModels;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 流水线专用百炼大模型调用器：
 * 1) 共享静态 system 前缀 + 动态 user 置底，最大化 Prefix Caching（并解析真实 cached_tokens）；
 * 2) 附带 X-Case-Affinity 请求头（适配市级多副本 Nginx Ketama 一致性哈希）；
 * 3) enable_thinking=true 强制走 stream=true 收集 reasoning_content 与最终 content，
 *    完全规避 DashScope 非流式报错并支持前端 Trace 展示推理过程。
 */
@Service
@RequiredArgsConstructor
public class BailianPipelineLlmClient {

    private final LexGuardLlmProperties llmProps;
    private final ObjectMapper objectMapper;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    public record LlmJsonResponse(JsonNode json, String rawContent, AnalysisModels.LlmCallMetrics metrics) {
    }

    public LlmJsonResponse callJson(String stage,
                                    String model,
                                    String caseId,
                                    String systemPrompt,
                                    String userPrompt,
                                    boolean enableThinking,
                                    int timeoutSeconds) throws Exception {
        long start = System.currentTimeMillis();
        String url = trimSlash(llmProps.getBaseUrl()) + "/chat/completions";

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("messages", List.of(
                Map.of("role", "system", "content", systemPrompt),
                Map.of("role", "user", "content", userPrompt)
        ));
        body.put("enable_thinking", enableThinking);
        body.put("temperature", enableThinking ? 0.2 : 0.1);
        if (enableThinking) {
            body.put("stream", true);
            body.put("stream_options", Map.of("include_usage", true));
        } else {
            body.put("stream", false);
        }

        String reqJson = objectMapper.writeValueAsString(body);
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(timeoutSeconds))
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + llmProps.getApiKey())
                .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .header("X-Case-Affinity", caseId == null ? "DEFAULT" : caseId)
                .POST(HttpRequest.BodyPublishers.ofString(reqJson, StandardCharsets.UTF_8))
                .build();

        if (enableThinking) {
            return executeStreamingCollect(stage, model, request, start);
        }
        return executeSync(stage, model, request, start);
    }

    private LlmJsonResponse executeSync(String stage, String model, HttpRequest request, long start) throws Exception {
        HttpResponse<String> resp = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IllegalStateException("Bailian LLM HTTP " + resp.statusCode() + ": " + resp.body());
        }
        JsonNode root = objectMapper.readTree(resp.body());
        String content = root.path("choices").path(0).path("message").path("content").asText("");
        JsonNode usage = root.path("usage");
        AnalysisModels.LlmCallMetrics metrics = AnalysisModels.LlmCallMetrics.builder()
                .stage(stage)
                .model(model)
                .thinkingEnabled(false)
                .promptTokens(usage.path("prompt_tokens").asInt(0))
                .cachedTokens(usage.path("prompt_tokens_details").path("cached_tokens").asInt(0))
                .completionTokens(usage.path("completion_tokens").asInt(0))
                .reasoningTokens(usage.path("completion_tokens_details").path("reasoning_tokens").asInt(0))
                .costMs(System.currentTimeMillis() - start)
                .build();
        return new LlmJsonResponse(parseJsonPayload(content), content, metrics);
    }

    private LlmJsonResponse executeStreamingCollect(String stage, String model, HttpRequest request, long start) throws Exception {
        HttpResponse<InputStream> resp = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream bodyStream = resp.body()) {
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                String errBody = new String(bodyStream.readAllBytes(), StandardCharsets.UTF_8);
                throw new IllegalStateException("Bailian Stream LLM HTTP " + resp.statusCode() + ": " + errBody);
            }

            StringBuilder contentBuf = new StringBuilder();
            StringBuilder reasoningBuf = new StringBuilder();
            int promptTokens = 0, cachedTokens = 0, completionTokens = 0, reasoningTokens = 0;

            try (BufferedReader reader = new BufferedReader(new InputStreamReader(bodyStream, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (!line.startsWith("data:")) {
                        continue;
                    }
                    String payload = line.substring(5).trim();
                    if (payload.isEmpty() || "[DONE]".equals(payload)) {
                        continue;
                    }
                    JsonNode chunk = objectMapper.readTree(payload);
                    JsonNode choices = chunk.path("choices");
                    if (choices.isArray() && !choices.isEmpty()) {
                        JsonNode delta = choices.get(0).path("delta");
                        String rc = delta.path("reasoning_content").asText("");
                        if (!rc.isEmpty()) {
                            reasoningBuf.append(rc);
                        }
                        String ct = delta.path("content").asText("");
                        if (!ct.isEmpty()) {
                            contentBuf.append(ct);
                        }
                    }
                    JsonNode usage = chunk.path("usage");
                    if (usage != null && !usage.isMissingNode() && !usage.isNull() && usage.has("prompt_tokens")) {
                        promptTokens = usage.path("prompt_tokens").asInt(0);
                        cachedTokens = usage.path("prompt_tokens_details").path("cached_tokens").asInt(0);
                        completionTokens = usage.path("completion_tokens").asInt(0);
                        reasoningTokens = usage.path("completion_tokens_details").path("reasoning_tokens").asInt(0);
                    }
                }
            }

            String reasoningStr = reasoningBuf.toString();
            String preview = reasoningStr.length() > 280 ? reasoningStr.substring(0, 280) + "..." : reasoningStr;
            AnalysisModels.LlmCallMetrics metrics = AnalysisModels.LlmCallMetrics.builder()
                    .stage(stage)
                    .model(model)
                    .thinkingEnabled(true)
                    .promptTokens(promptTokens)
                    .cachedTokens(cachedTokens)
                    .completionTokens(completionTokens)
                    .reasoningTokens(reasoningTokens)
                    .costMs(System.currentTimeMillis() - start)
                    .reasoningPreview(preview)
                    .build();

            String finalContent = contentBuf.toString();
            return new LlmJsonResponse(parseJsonPayload(finalContent), finalContent, metrics);
        }
    }

    private JsonNode parseJsonPayload(String raw) throws Exception {
        if (raw == null || raw.isBlank()) {
            return objectMapper.createObjectNode();
        }
        String trimmed = raw.trim();
        if (trimmed.startsWith("```")) {
            int nl = trimmed.indexOf('\n');
            if (nl > 0) {
                trimmed = trimmed.substring(nl + 1);
            }
            if (trimmed.endsWith("```")) {
                trimmed = trimmed.substring(0, trimmed.length() - 3);
            }
            trimmed = trimmed.trim();
        }
        int firstBrace = trimmed.indexOf('{');
        int lastBrace = trimmed.lastIndexOf('}');
        if (firstBrace >= 0 && lastBrace > firstBrace) {
            trimmed = trimmed.substring(firstBrace, lastBrace + 1);
        }
        return objectMapper.readTree(trimmed);
    }

    private String trimSlash(String url) {
        return url != null && url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
}
