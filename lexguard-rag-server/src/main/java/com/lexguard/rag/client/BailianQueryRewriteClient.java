package com.lexguard.rag.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lexguard.common.prompt.PromptTemplateProvider;
import com.lexguard.rag.config.LexGuardLlmProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * 基于 Spring AI 1.1 {@link ChatClient}（qwen-flash 关思考，temperature=0.0）的法律检索意图分流与忠实改写客户端：
 * - 模板统一由 {@link PromptTemplateProvider}（Nacos lexguard-prompts.yaml）动态下发与热更新，代码中不硬编码 Prompt；
 * - 显式做二选一意图分流（ARTICLE_LOOKUP 查条号严禁脑补内容 vs FACT_SEARCH 案情转法言法语严禁猜条号），
 *   遵循“Prompt + Few-Shot 管软语义、代码只守硬红线”原则，不在 Java 侧用脆弱正则篡改改写结果；
 * - 4.5s 超时、JSON 异常或公有云内容安全审核拦截时自动降级回原始问题（queryType=FALLBACK），绝不阻断主检索。
 */
@Slf4j
@Component
public class BailianQueryRewriteClient {

    public static final String QUERY_TYPE_ARTICLE_LOOKUP = "ARTICLE_LOOKUP";
    public static final String QUERY_TYPE_FACT_SEARCH = "FACT_SEARCH";
    public static final String QUERY_TYPE_FALLBACK = "FALLBACK";
    public static final String QUERY_TYPE_BYPASSED = "BYPASSED";

    private static final String PROMPT_KEY = "RAG_QUERY_REWRITE";
    private static final long REWRITE_TIMEOUT_MS = 4500L;

    private final ChatClient chatClient;
    private final PromptTemplateProvider promptProvider;
    private final LexGuardLlmProperties props;
    private final ObjectMapper objectMapper;

    public BailianQueryRewriteClient(ChatClient.Builder chatClientBuilder,
                                     PromptTemplateProvider promptProvider,
                                     LexGuardLlmProperties props,
                                     ObjectMapper objectMapper) {
        this.chatClient = chatClientBuilder.build();
        this.promptProvider = promptProvider;
        this.props = props;
        this.objectMapper = objectMapper;
    }

    public record RewriteResult(String queryType,
                                String targetLawName,
                                String targetArticleNo,
                                String rewrittenQuery,
                                List<String> keywords) {
    }

    public RewriteResult rewrite(String rawQuery, List<String> recentTurns) {
        if (rawQuery == null || rawQuery.isBlank()) {
            return new RewriteResult(QUERY_TYPE_FALLBACK, "", "", "", List.of());
        }
        if (props.getApiKey() == null || props.getApiKey().isBlank()) {
            return new RewriteResult(QUERY_TYPE_FALLBACK, "", "", rawQuery, List.of());
        }

        String historyText = (recentTurns == null || recentTurns.isEmpty())
                ? "无"
                : String.join("\n", recentTurns);
        String prompt = promptProvider.render(PROMPT_KEY, Map.of(
                "recentTurns", historyText,
                "rawQuery", rawQuery
        ));
        if (prompt == null || prompt.isBlank()) {
            log.warn("Prompt template '{}' is empty, falling back to rawQuery.", PROMPT_KEY);
            return new RewriteResult(QUERY_TYPE_FALLBACK, "", "", rawQuery, List.of());
        }

        OpenAiChatOptions options = OpenAiChatOptions.builder()
                .model(props.getLightModel())
                .temperature(0.0)
                .maxTokens(240)
                .extraBody(Map.of("enable_thinking", false))
                .build();

        CompletableFuture<String> future = CompletableFuture.supplyAsync(() ->
                chatClient.prompt()
                        .options(options)
                        .user(prompt)
                        .call()
                        .content()
        );

        try {
            String content = future.get(REWRITE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            return parseResponse(rawQuery, content, objectMapper);
        } catch (Exception e) {
            future.cancel(true);
            log.warn("Query rewrite fallback to rawQuery due to: {}", e.getMessage());
            return new RewriteResult(QUERY_TYPE_FALLBACK, "", "", rawQuery, List.of());
        }
    }

    public static RewriteResult parseResponse(String rawQuery, String modelContent, ObjectMapper mapper) throws Exception {
        String cleaned = stripCodeFence(modelContent);
        JsonNode parsed = mapper.readTree(cleaned);
        String queryType = normalizeQueryType(parsed.path("queryType").asText(""));
        // 仅 ARTICLE_LOOKUP 允许提取结构化法名/条号用于范围过滤与精确直查，FACT_SEARCH 保持全库开放防漏跨法典条文
        String targetLawName = QUERY_TYPE_ARTICLE_LOOKUP.equals(queryType)
                ? stripBookQuotes(parsed.path("targetLawName").asText(""))
                : "";
        String targetArticleNo = QUERY_TYPE_ARTICLE_LOOKUP.equals(queryType)
                ? parsed.path("targetArticleNo").asText("").trim()
                : "";
        String rewritten = parsed.path("rewrittenQuery").asText(rawQuery).trim();
        List<String> keywords = new ArrayList<>();
        if (parsed.has("keywords") && parsed.get("keywords").isArray()) {
            for (JsonNode k : parsed.get("keywords")) {
                String kw = k.asText("").trim();
                if (!kw.isEmpty()) {
                    keywords.add(kw);
                }
            }
        }
        return new RewriteResult(
                queryType,
                targetLawName,
                targetArticleNo,
                rewritten.isBlank() ? rawQuery : rewritten,
                keywords
        );
    }

    private static String stripBookQuotes(String name) {
        if (name == null) {
            return "";
        }
        return name.replace("《", "").replace("》", "").trim();
    }

    private static String normalizeQueryType(String rawType) {
        if (rawType == null || rawType.isBlank()) {
            return QUERY_TYPE_FACT_SEARCH;
        }
        String normalized = rawType.trim().toUpperCase(Locale.ROOT);
        if (QUERY_TYPE_ARTICLE_LOOKUP.equals(normalized)) {
            return QUERY_TYPE_ARTICLE_LOOKUP;
        }
        return QUERY_TYPE_FACT_SEARCH;
    }

    private static String stripCodeFence(String s) {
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
}
