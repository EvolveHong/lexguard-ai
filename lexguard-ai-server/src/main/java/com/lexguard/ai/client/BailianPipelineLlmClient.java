package com.lexguard.ai.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lexguard.ai.infrastructure.config.AiServerProperties;
import com.lexguard.ai.model.AnalysisModels;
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
 * 【平面一：四层分析管线专用百炼大模型直连客户端】
 * <p>
 * 基于 JDK {@link HttpClient} 直连阿里云百炼（DashScope OpenAI 兼容协议 {@code /chat/completions}），
 * 专用于平面一各质检/推理阶段的结构化 JSON 抽取与深度分析调用。
 * <p>
 * 核心设计意图（为何独立于平面二的 Spring AI {@code ChatModel}）：
 * <ol>
 *     <li><b>{@code enable_thinking} 分级路由</b>：
 *         L1/L2 轻任务（错别字/口语/要件抽取）关闭思考、低温度（0.1）同步直返，压低耗时；
 *         L3/L4 深度推理（冲突研判/量刑建议）开启思考（0.2 温度）并按百炼要求强制走流式收集，
 *         同时分离采集 {@code reasoning_content}（思维链）与 {@code content}（结构化 JSON 正文）。</li>
 *     <li><b>Prefix Caching 案件亲和路由</b>：
 *         所有请求透传 {@code X-Case-Affinity: <caseId>}，引导网关将同案各阶段请求路由至同一推理实例，
 *         最大化 System Prompt 与案件背景的前缀缓存命中率，并记录 {@code cached_tokens} 指标。</li>
 *     <li><b>JSON 容错抽取与上层无 Key Mock 降级</b>：
 *         自动剥离大模型偶发包裹的 Markdown 代码围栏与前后闲聊文本；当本地未配置 API Key 或网络/HTTP 异常时，
 *         本客户端显式抛出异常，由上层 Workflow 管线统一触发离线确定性 Mock 降级，保障演示与弱网环境可用。</li>
 * </ol>
 */
@Service
@RequiredArgsConstructor
public class BailianPipelineLlmClient {

    private final AiServerProperties serverProps;
    private final ObjectMapper objectMapper;

    /** 独立共享的 HTTP 客户端，设置 10 秒建连超时，读取超时由每次调用按阶段单独指定 */
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    /**
     * 结构化 LLM 调用结果封装。
     *
     * @param json       经清洗容错解析后的 JSON 树节点
     * @param rawContent 模型输出的原始文本内容（不含思维链）
     * @param metrics    本次调用的 Token 消耗、前缀缓存命中、思考耗时等观测指标
     */
    public record LlmJsonResponse(JsonNode json, String rawContent, AnalysisModels.LlmCallMetrics metrics) {
    }

    /**
     * 向百炼发起一次结构化 JSON 推理调用，并按 {@code enableThinking} 自动选择同步直返或流式收集通道。
     *
     * @param stage          所属管线阶段标识（用于打点监控，如 {@code L2_QC}、{@code L3_CONFLICT}）
     * @param model          目标模型名（轻任务走 {@code lightModel}，深推理走 {@code reasoningModel}）
     * @param caseId         案件编号，写入 {@code X-Case-Affinity} 请求头以提升 Prefix Caching 命中率
     * @param systemPrompt   系统提示词（固定前缀，便于命中缓存）
     * @param userPrompt     本阶段动态用户输入（笔录内容/事实卡等）
     * @param enableThinking 是否启用深度思考模式；为 {@code true} 时自动切换 SSE 流式收集并请求 usage 统计
     * @param timeoutSeconds 本次请求的端到端读取超时秒数
     * @return 解析后的 JSON 响应与调用指标
     */
    public LlmJsonResponse callJson(String stage,
                                    String model,
                                    String caseId,
                                    String systemPrompt,
                                    String userPrompt,
                                    boolean enableThinking,
                                    int timeoutSeconds) throws Exception {
        long start = System.currentTimeMillis();
        String url = trimSlash(serverProps.getLlm().getBaseUrl()) + "/chat/completions";

        // 构造 OpenAI 兼容请求体：按是否开启思考做温度与传输模式分级路由
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("messages", List.of(
                Map.of("role", "system", "content", systemPrompt),
                Map.of("role", "user", "content", userPrompt)
        ));
        body.put("enable_thinking", enableThinking);
        body.put("temperature", enableThinking ? 0.2 : 0.1);
        if (enableThinking) {
            // 百炼思考模式要求使用流式协议；显式打开 include_usage 以在末帧收回完整 Token 与缓存统计
            body.put("stream", true);
            body.put("stream_options", Map.of("include_usage", true));
        } else {
            body.put("stream", false);
        }

        String reqJson = objectMapper.writeValueAsString(body);
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(timeoutSeconds))
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + serverProps.getLlm().getApiKey())
                .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                // 透传案件亲和键，提升同案多阶段请求在推理侧的 Prefix Caching 命中率
                .header("X-Case-Affinity", caseId == null ? "DEFAULT" : caseId)
                .POST(HttpRequest.BodyPublishers.ofString(reqJson, StandardCharsets.UTF_8))
                .build();

        if (enableThinking) {
            return executeStreamingCollect(stage, model, request, start);
        }
        return executeSync(stage, model, request, start);
    }

    /**
     * 同步非流式执行路径（适用于 {@code enableThinking = false} 的轻推理阶段）：
     * 一次性读取响应体并提取 {@code usage}（含 {@code cached_tokens}）与最终 JSON 内容。
     */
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

    /**
     * 流式收集执行路径（适用于 {@code enableThinking = true} 的深度思考阶段）：
     * 逐行解析百炼 SSE {@code data:} 帧，将思维链增量（{@code reasoning_content}）与正式答案增量（{@code content}）
     * 分别归集，并在末帧读取完整 Token 用量，同时截断保留前 280 字思维链摘要供监控审阅。
     */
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
                        // 单独收集深度思考过程，避免混入结构化 JSON 正文
                        String rc = delta.path("reasoning_content").asText("");
                        if (!rc.isEmpty()) {
                            reasoningBuf.append(rc);
                        }
                        String ct = delta.path("content").asText("");
                        if (!ct.isEmpty()) {
                            contentBuf.append(ct);
                        }
                    }
                    // stream_options.include_usage=true 时，末帧会携带完整 usage 统计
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

    /**
     * 容错清洗并解析大模型输出中的 JSON 对象：
     * <ol>
     *     <li>空文本直接返回空 {@code ObjectNode}；</li>
     *     <li>剥离首尾可能存在的 Markdown 代码块围栏（如 {@code ```json ... ```}）；</li>
     *     <li>按最外层 {@code '{'} 与 {@code '}'} 切片，过滤模型前后附带的自然语言解释后再反序列化。</li>
     * </ol>
     */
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

    /** 去除 Base URL 尾部多余斜杠，避免拼出双斜杠路径 */
    private String trimSlash(String url) {
        return url != null && url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
}
