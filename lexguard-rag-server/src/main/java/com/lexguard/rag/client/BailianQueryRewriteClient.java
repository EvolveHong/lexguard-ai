package com.lexguard.rag.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lexguard.common.prompt.PromptTemplateProvider;
import com.lexguard.rag.config.LexGuardLlmProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * 基于 Spring AI 1.1 {@link ChatClient}（qwen-flash 关思考）的法律检索 Query Rewrite 客户端：
 * - 模板统一由 {@link PromptTemplateProvider}（Nacos lexguard-prompts.yaml）动态下发与热更新，代码中不硬编码 Prompt；
 * - 严禁自行猜测具体法条编号（防新法修订条号漂移污染 BM25），4.5s 超时自动降级回原始问题。
 */
@Slf4j
@Component
public class BailianQueryRewriteClient {

    private static final String PROMPT_KEY = "RAG_QUERY_REWRITE";
    private static final long REWRITE_TIMEOUT_MS = 4500L;
    private static final Pattern ARTICLE_NO_PATTERN = Pattern.compile(
            "第[一二三四五六七八九十百千零〇0-9]+条(?:之[一二三四五六七八九十0-9]+)?"
    );

    private final ObjectProvider<ChatClient.Builder> chatClientBuilderProvider;
    private final ObjectProvider<PromptTemplateProvider> promptProvider;
    private final LexGuardLlmProperties props;
    private final ObjectMapper objectMapper;
    private volatile ChatClient chatClient;

    public BailianQueryRewriteClient(ObjectProvider<ChatClient.Builder> chatClientBuilderProvider,
                                     ObjectProvider<PromptTemplateProvider> promptProvider,
                                     LexGuardLlmProperties props,
                                     ObjectMapper objectMapper) {
        this.chatClientBuilderProvider = chatClientBuilderProvider;
        this.promptProvider = promptProvider;
        this.props = props;
        this.objectMapper = objectMapper;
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

        PromptTemplateProvider provider = promptProvider.getIfAvailable();
        if (provider == null) {
            log.warn("PromptTemplateProvider unavailable, skipping query rewrite.");
            return new RewriteResult(rawQuery, List.of());
        }

        String historyText = (recentTurns == null || recentTurns.isEmpty())
                ? "无"
                : String.join("\n", recentTurns);
        String prompt = provider.render(PROMPT_KEY, Map.of(
                "recentTurns", historyText,
                "rawQuery", rawQuery
        ));
        if (prompt == null || prompt.isBlank()) {
            log.warn("Prompt template '{}' is empty, falling back to rawQuery.", PROMPT_KEY);
            return new RewriteResult(rawQuery, List.of());
        }

        ChatClient client = getOrCreateChatClient();
        if (client == null) {
            log.warn("Spring AI ChatClient.Builder unavailable, skipping query rewrite.");
            return new RewriteResult(rawQuery, List.of());
        }

        OpenAiChatOptions options = OpenAiChatOptions.builder()
                .model(props.getLightModel())
                .temperature(0.1)
                .maxTokens(200)
                .extraBody(Map.of("enable_thinking", false))
                .build();

        CompletableFuture<String> future = CompletableFuture.supplyAsync(() ->
                client.prompt()
                        .options(options)
                        .user(prompt)
                        .call()
                        .content()
        );

        try {
            String content = future.get(REWRITE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            String cleaned = stripCodeFence(content);
            JsonNode parsed = objectMapper.readTree(cleaned);
            boolean userMentionedArticle = ARTICLE_NO_PATTERN.matcher(rawQuery).find();
            String rewritten = sanitizeArticleGuess(parsed.path("rewrittenQuery").asText(rawQuery), userMentionedArticle);
            List<String> keywords = new ArrayList<>();
            if (parsed.has("keywords") && parsed.get("keywords").isArray()) {
                for (JsonNode k : parsed.get("keywords")) {
                    String kw = k.asText("").trim();
                    if (kw.isEmpty()) {
                        continue;
                    }
                    // 防御性代码兜底：若用户未提条号，直接剔除模型偷塞的具体条号词
                    if (!userMentionedArticle && ARTICLE_NO_PATTERN.matcher(kw).find()) {
                        continue;
                    }
                    keywords.add(kw);
                }
            }
            return new RewriteResult(rewritten.isBlank() ? rawQuery : rewritten, keywords);
        } catch (Exception e) {
            future.cancel(true);
            log.warn("Query rewrite fallback to rawQuery due to: {}", e.getMessage());
            return new RewriteResult(rawQuery, List.of());
        }
    }

    private ChatClient getOrCreateChatClient() {
        ChatClient cached = this.chatClient;
        if (cached != null) {
            return cached;
        }
        synchronized (this) {
            if (this.chatClient == null) {
                ChatClient.Builder builder = chatClientBuilderProvider.getIfAvailable();
                if (builder != null) {
                    this.chatClient = builder.build();
                }
            }
            return this.chatClient;
        }
    }

    public static String sanitizeArticleGuess(String text, boolean userMentionedArticle) {
        if (text == null || text.isBlank() || userMentionedArticle) {
            return text == null ? "" : text.trim();
        }
        return ARTICLE_NO_PATTERN.matcher(text).replaceAll("").replaceAll("\\s{2,}", " ").trim();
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
}
