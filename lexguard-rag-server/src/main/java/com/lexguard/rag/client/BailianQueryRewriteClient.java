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

    /** 意图类型：定向查法条（用户明确指定法名/条号，启用 Self-Query 法典过滤与精确条号直查） */
    public static final String QUERY_TYPE_ARTICLE_LOOKUP = "ARTICLE_LOOKUP";
    /** 意图类型：案情事实检索（口语化案情转法言法语，保持全库开放以防遗漏跨法典条文） */
    public static final String QUERY_TYPE_FACT_SEARCH = "FACT_SEARCH";
    /** 意图类型：降级兜底（无 Key、模板缺失、4.5s 超时或 JSON 异常时直接回退原问句） */
    public static final String QUERY_TYPE_FALLBACK = "FALLBACK";
    /** 意图类型：旁路跳过（调用方显式关闭改写开关时由检索服务标记） */
    public static final String QUERY_TYPE_BYPASSED = "BYPASSED";

    /** Nacos Prompt 配置键名 */
    private static final String PROMPT_KEY = "RAG_QUERY_REWRITE";
    /** 改写单次调用硬超时阈值（4.5 秒），超限立即取消任务并降级不阻塞主检索 */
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

    /**
     * 检索查询意图分流与忠实改写结果。
     *
     * @param queryType       意图分类标签（ARTICLE_LOOKUP / FACT_SEARCH / FALLBACK）
     * @param targetLawName   抽取的目标法名（已剥离书名号；仅 ARTICLE_LOOKUP 非空）
     * @param targetArticleNo 抽取的目标中文条号（仅 ARTICLE_LOOKUP 非空）
     * @param rewrittenQuery  改写后的法律检索查询文本（空结果时自动兜底为 rawQuery）
     * @param keywords        提取的法律核心检索词列表（供 BM25 2.0x boost 使用）
     */
    public record RewriteResult(String queryType,
                                String targetLawName,
                                String targetArticleNo,
                                String rewrittenQuery,
                                List<String> keywords) {
    }

    /**
     * 调用 qwen-flash（关思考、temperature=0.0）执行法律查询意图分流与忠实改写。
     * 任何配置缺失、超时或模型输出解析异常均安全降级为 {@code QUERY_TYPE_FALLBACK + rawQuery}。
     *
     * @param rawQuery    用户或上游工作流原始查询语句
     * @param recentTurns 最近多轮对话上下文（用于指代消解，可为空）
     * @return 结构化改写结果
     */
    public RewriteResult rewrite(String rawQuery, List<String> recentTurns) {
        if (rawQuery == null || rawQuery.isBlank()) {
            return new RewriteResult(QUERY_TYPE_FALLBACK, "", "", "", List.of());
        }
        if (props.getApiKey() == null || props.getApiKey().isBlank()) {
            return new RewriteResult(QUERY_TYPE_FALLBACK, "", "", rawQuery, List.of());
        }

        // 1. 组装最近多轮历史并渲染 Nacos 托管的改写 Prompt 模板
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

        // 2. 轻量模型参数：温度置 0 保确定性，显式关闭思考模式压低首字延迟
        OpenAiChatOptions options = OpenAiChatOptions.builder()
                .model(props.getLightModel())
                .temperature(0.0)
                .maxTokens(240)
                .extraBody(Map.of("enable_thinking", false))
                .build();

        // 3. 异步提交并施加 4.5s 硬超时保护，超时中断并无缝回退原问句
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

    /**
     * 解析模型返回的 JSON 改写载荷，实施硬边界守卫：
     * 自动剥离 Markdown 代码围栏，且仅当意图为 {@code ARTICLE_LOOKUP} 时放行法名与条号抽取结果。
     */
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

    /** 去除法名外层的中文书名号《》与首尾空白，便于后续与法规目录做边界对齐 */
    private static String stripBookQuotes(String name) {
        if (name == null) {
            return "";
        }
        return name.replace("《", "").replace("》", "").trim();
    }

    /** 归一化模型输出的 queryType：非明确 ARTICLE_LOOKUP 一律归为 FACT_SEARCH，防止未知枚举触发误过滤 */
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

    /** 剥离模型偶发包裹在 JSON 外的 ```json ... ``` 代码围栏 */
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
