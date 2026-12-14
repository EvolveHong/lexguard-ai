package com.lexguard.server.qa;

import com.lexguard.common.model.LexGuardConstants;
import com.lexguard.common.prompt.PromptTemplateProvider;
import com.lexguard.common.security.PoliceContextHolder;
import com.lexguard.common.security.PolicePrincipal;
import com.lexguard.rag.config.LexGuardLlmProperties;
import com.lexguard.server.model.AnalysisModels;
import com.lexguard.server.service.GpuQuotaDebounceService;
import com.lexguard.server.service.NoteProjectionAndResultStore;
import jakarta.annotation.PostConstruct;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RTopic;
import org.redisson.api.RedissonClient;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Scheduler;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;

/**
 * 案件级/法条流式智能问答引擎：
 * - Spring MVC SseEmitter 立即释放 Tomcat 线程 + Flux.publishOn(sseScheduler) 切离 Netty EventLoop；
 * - 独立预留前台问答 GPU 池 lg:limit:gpu:qa（5路，不被后台审讯分析饿死）；
 * - 自定义 BudgetAndDisclaimerAdvisor（32K 截断 + 免责声明）；
 * - 经 JwtScopedToolCallback 动态透传当前民警 JWT 调用 8082 MCP Server 4 个 ABAC 工具；
 * - Redisson RTopic("lg:qa:stop") 支持集群跨节点主动取消流式生成。
 */
@Slf4j
@Service
public class SmartQaService {

    private static final int MAX_MEMORY_TURNS = 5;

    private final ChatClient.Builder chatClientBuilder;
    private final ObjectProvider<ToolCallbackProvider> mcpToolProvider;
    private final BudgetAndDisclaimerAdvisor budgetAndDisclaimerAdvisor;
    private final PromptTemplateProvider promptProvider;
    private final LexGuardLlmProperties llmProps;
    private final GpuQuotaDebounceService quotaDebounceService;
    private final NoteProjectionAndResultStore resultStore;
    private final RedissonClient redissonClient;
    private final Scheduler sseScheduler;

    public SmartQaService(ChatClient.Builder chatClientBuilder,
                          ObjectProvider<ToolCallbackProvider> mcpToolProvider,
                          BudgetAndDisclaimerAdvisor budgetAndDisclaimerAdvisor,
                          PromptTemplateProvider promptProvider,
                          LexGuardLlmProperties llmProps,
                          GpuQuotaDebounceService quotaDebounceService,
                          NoteProjectionAndResultStore resultStore,
                          RedissonClient redissonClient,
                          @Qualifier("sseScheduler") Scheduler sseScheduler) {
        this.chatClientBuilder = chatClientBuilder;
        this.mcpToolProvider = mcpToolProvider;
        this.budgetAndDisclaimerAdvisor = budgetAndDisclaimerAdvisor;
        this.promptProvider = promptProvider;
        this.llmProps = llmProps;
        this.quotaDebounceService = quotaDebounceService;
        this.resultStore = resultStore;
        this.redissonClient = redissonClient;
        this.sseScheduler = sseScheduler;
    }

    private final Map<String, Disposable> activeStreams = new ConcurrentHashMap<>();
    private final Map<String, Deque<Message>> sessionMemory = new ConcurrentHashMap<>();

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class QaStreamRequest {
        private String sessionId;
        private String caseId;
        private String documentId;
        private String question;
    }

    @PostConstruct
    public void subscribeClusterStopTopic() {
        try {
            RTopic topic = redissonClient.getTopic(LexGuardConstants.REDIS_TOPIC_QA_STOP);
            topic.addListener(String.class, (channel, streamId) -> cancelLocalStream(streamId));
            log.info("Subscribed Redisson RTopic {} for cross-node QA stop.", LexGuardConstants.REDIS_TOPIC_QA_STOP);
        } catch (Exception e) {
            log.warn("Failed to subscribe QA stop RTopic: {}", e.getMessage());
        }
    }

    public SseEmitter streamAnswer(QaStreamRequest req) {
        SseEmitter emitter = new SseEmitter(180_000L);
        String streamId = "QA_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String sessionId = (req.getSessionId() == null || req.getSessionId().isBlank()) ? streamId : req.getSessionId();

        // 在 Tomcat 入口线程立即捕获当前民警 JWT 与身份主体（绝不在异步线程再读 ThreadLocal！）
        PolicePrincipal principal = PoliceContextHolder.getPrincipal();
        String rawJwt = PoliceContextHolder.getRawJwt();

        String qaPermit = quotaDebounceService.tryAcquireQaPermit();
        if (qaPermit == null) {
            sendEventQuietly(emitter, "error", Map.of("message", "当前智能问答并发已满，请稍后重试"));
            emitter.complete();
            return emitter;
        }

        // 仅预注入轻量常驻上下文（当前案事实卡摘要，全案历史/图谱/法规交给 MCP 按需调用，零重叠！）
        String systemPrompt = buildQaSystemPrompt(req, principal);
        List<Message> history = getSessionHistory(sessionId);

        OpenAiChatOptions options = OpenAiChatOptions.builder()
                .model(llmProps.getReasoningModel())
                .extraBody(Map.of("enable_thinking", false))
                .httpHeaders(Map.of("X-Case-Affinity", req.getCaseId() == null ? "QA_GENERAL" : req.getCaseId()))
                .temperature(0.2)
                .build();

        ToolCallback[] scopedMcpTools = buildScopedMcpTools();

        ChatClient chatClient = chatClientBuilder
                .defaultAdvisors(budgetAndDisclaimerAdvisor)
                .build();

        sendEventQuietly(emitter, "start", Map.of(
                "streamId", streamId,
                "sessionId", sessionId,
                "authorizedUser", principal == null ? "" : principal.userName() + "(" + principal.orgName() + ")",
                "mcpToolsLoaded", scopedMcpTools.length
        ));

        StringBuilder answerBuf = new StringBuilder();
        var promptSpec = chatClient.prompt()
                .options(options)
                .system(systemPrompt)
                .messages(history)
                .user(req.getQuestion())
                .toolContext(Map.of(
                        JwtScopedToolCallback.CTX_JWT, rawJwt == null ? "" : rawJwt,
                        JwtScopedToolCallback.CTX_PRINCIPAL, principal == null ? "" : principal
                ));

        if (scopedMcpTools.length > 0) {
            promptSpec.toolCallbacks(scopedMcpTools);
        }

        Flux<String> tokenFlux = promptSpec.stream().content();

        Disposable disposable = tokenFlux
                .publishOn(sseScheduler)
                .doFinally(signal -> {
                    activeStreams.remove(streamId);
                    quotaDebounceService.releaseQaPermit(qaPermit);
                })
                .subscribe(
                        token -> {
                            answerBuf.append(token);
                            sendEventQuietly(emitter, "delta", Map.of("text", token));
                        },
                        err -> {
                            log.warn("QA stream {} failed: {}", streamId, err.getMessage());
                            sendEventQuietly(emitter, "error", Map.of("message", "模型流式响应异常: " + err.getMessage()));
                            emitter.complete();
                        },
                        () -> {
                            appendSessionHistory(sessionId, req.getQuestion(), answerBuf.toString());
                            sendEventQuietly(emitter, "done", Map.of("streamId", streamId, "length", answerBuf.length()));
                            emitter.complete();
                        }
                );

        activeStreams.put(streamId, disposable);
        emitter.onCompletion(() -> cancelLocalStream(streamId));
        emitter.onTimeout(() -> cancelLocalStream(streamId));
        return emitter;
    }

    public Map<String, Object> stopStream(String streamId) {
        boolean localStopped = cancelLocalStream(streamId);
        if (!localStopped) {
            // 本地未命中时，通过 Redisson RTopic 广播全集群节点释放上游流
            redissonClient.getTopic(LexGuardConstants.REDIS_TOPIC_QA_STOP).publish(streamId);
        }
        return Map.of("streamId", streamId, "localStopped", localStopped, "broadcasted", !localStopped);
    }

    private boolean cancelLocalStream(String streamId) {
        if (streamId == null) {
            return false;
        }
        Disposable d = activeStreams.remove(streamId);
        if (d != null && !d.isDisposed()) {
            d.dispose();
            return true;
        }
        return false;
    }

    private ToolCallback[] buildScopedMcpTools() {
        try {
            ToolCallbackProvider provider = mcpToolProvider.getIfAvailable();
            if (provider == null) {
                return new ToolCallback[0];
            }
            ToolCallback[] raw = provider.getToolCallbacks();
            if (raw.length == 0) {
                return new ToolCallback[0];
            }
            return Arrays.stream(raw)
                    .map(JwtScopedToolCallback::new)
                    .toArray(ToolCallback[]::new);
        } catch (Exception e) {
            log.warn("MCP tools temporarily unavailable (8082 offline?): {}", e.getMessage());
            return new ToolCallback[0];
        }
    }

    private String buildQaSystemPrompt(QaStreamRequest req, PolicePrincipal principal) {
        String userInfo = principal == null
                ? ""
                : "当前登录民警：" + principal.userName() + "（" + principal.orgName() + "）。";

        StringBuilder caseCtx = new StringBuilder();
        if (req.getCaseId() != null && !req.getCaseId().isBlank()) {
            caseCtx.append("当前焦点案件ID：").append(req.getCaseId()).append("\n");
            List<AnalysisModels.FactCard> cards = resultStore.loadCaseFactCards(req.getCaseId());
            if (!cards.isEmpty()) {
                caseCtx.append("[当前案件已抽取事实卡摘要]\n");
                for (AnalysisModels.FactCard fc : cards) {
                    if (req.getDocumentId() != null && !req.getDocumentId().isBlank() && !req.getDocumentId().equals(fc.getDocumentId())) {
                        continue;
                    }
                    caseCtx.append("- 文书 ").append(fc.getDocumentId()).append("（").append(fc.getPersonName()).append("/")
                            .append(fc.getPersonRole()).append("）：");
                    if (fc.getFacts() != null) {
                        fc.getFacts().forEach(f -> caseCtx.append(f.getDim()).append("=").append(f.getValue()).append("；"));
                    }
                    caseCtx.append("\n");
                }
            }
        }
        return promptProvider.render("QA_SYSTEM_PROMPT", Map.of(
                "userInfo", userInfo,
                "caseContext", caseCtx.toString().trim()
        )).trim();
    }

    private List<Message> getSessionHistory(String sessionId) {
        Deque<Message> deque = sessionMemory.get(sessionId);
        return deque == null ? List.of() : new ArrayList<>(deque);
    }

    private void appendSessionHistory(String sessionId, String q, String a) {
        Deque<Message> deque = sessionMemory.computeIfAbsent(sessionId, k -> new ConcurrentLinkedDeque<>());
        deque.addLast(new UserMessage(q));
        deque.addLast(new AssistantMessage(a));
        while (deque.size() > MAX_MEMORY_TURNS * 2) {
            deque.pollFirst();
        }
    }

    private void sendEventQuietly(SseEmitter emitter, String name, Object data) {
        try {
            emitter.send(SseEmitter.event().name(name).data(data));
        } catch (Exception ignored) {
        }
    }
}
