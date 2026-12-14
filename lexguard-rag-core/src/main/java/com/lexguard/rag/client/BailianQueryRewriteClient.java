package com.lexguard.rag.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lexguard.rag.config.LexGuardLlmProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * 基于 Spring AI 1.1 {@link ChatClient}（qwen-flash 关思考）的法律检索 Query Rewrite 客户端：
 * 结合近 3 轮对话消除指代并转为规范法言法语检索词；
 * 严禁自行猜测具体法条编号（防新法修订条号漂移污染 BM25），4.5s 超时自动降级回原始问题。
 */
@Slf4j
@Component
public class BailianQueryRewriteClient {

    private static final long REWRITE_TIMEOUT_MS = 4500L;
    private static final Pattern ARTICLE_NO_PATTERN = Pattern.compile(
            "第[一二三四五六七八九十百千零〇0-9]+条(?:之[一二三四五六七八九十0-9]+)?"
    );

    private final ChatClient chatClient;
    private final LexGuardLlmProperties props;
    private final ObjectMapper objectMapper;

    public BailianQueryRewriteClient(ChatClient.Builder chatClientBuilder,
                                     LexGuardLlmProperties props,
                                     ObjectMapper objectMapper) {
        this.chatClient = chatClientBuilder.build();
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

        String historyText = (recentTurns == null || recentTurns.isEmpty())
                ? "无"
                : String.join("\n", recentTurns);

        String prompt = """
                你是公安法制知识库检索改写专家。请结合[近3轮对话]，将[民警当前提问]消除上下文指代并改写为规范、精准的书面法律检索表达，供 BM25 与向量混合检索使用。
                严格遵守以下规则：
                1. 若当前提问依赖前文语境（如代词指代、省略主语或追问情节），结合历史对话补全完整语义；若无历史对话，忠实原意不发散；
                2. 将口语化描述转换为规范的书面法律行为要件词、违法犯罪概念与裁量情形；
                3. 除非用户原话明确提及具体条号，否则严禁自行猜测或补充任何具体法条编号（如“第XX条”），防止法条修订导致条号错配；
                4. keywords 提炼 2~5 个精炼的书面法律核心词，避免停用词和宽泛词（如“如何”“怎么”“处罚”“规定”）。
                仅输出合法的纯 JSON，不要附加任何解释或 Markdown 标记：
                {"rewrittenQuery":"改写后的规范检索句","keywords":["核心词1","核心词2"]}

                [近3轮对话]
                %s
                [民警当前提问]
                %s
                """.formatted(historyText, rawQuery);

        OpenAiChatOptions options = OpenAiChatOptions.builder()
                .model(props.getLightModel())
                .temperature(0.1)
                .maxTokens(200)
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
                    // 防御性代码兜底：若用户未提条号，直接剔除模型偷塞的具体条号词（如“刑法第303条”）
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
