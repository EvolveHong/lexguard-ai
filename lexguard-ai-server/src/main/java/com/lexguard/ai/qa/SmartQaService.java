package com.lexguard.ai.qa;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lexguard.ai.infrastructure.config.AiServerProperties;
import com.lexguard.ai.service.GpuQuotaDebounceService;
import com.lexguard.common.model.LexGuardConstants;
import com.lexguard.common.prompt.PromptTemplateProvider;
import com.lexguard.common.security.PoliceContextHolder;
import com.lexguard.common.security.PolicePrincipal;
import jakarta.annotation.PostConstruct;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RTopic;
import org.redisson.api.RedissonClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.model.MessageAggregator;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.chat.prompt.Prompt;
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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 【平面二：Agent 智能问答引擎（单循环非阻塞交错块流 Agent Harness）】
 * 严格对标 Claude Code (QueryEngine + content_block_*) 与 DeepSeek Harness (dsh-agent-loop + BlockAssembler)：
 * 1. Progressive Disclosure（按需拉取）：System Prompt 仅注入民警身份与焦点案件 ID，绝不绕过 8083 ABAC 预灌案情摘要，
 *    所有案情、笔录、图谱、办案区状态与法条均 100% 经 8082 纯薄 MCP 网关实时查证；
 * 2. 统一交错块流 SSE 协议（turn_start / block_start[lazy] / block_delta / block_stop / tool_use_start / tool_use_result / turn_done），
 *    前后端与上下文严格 Single Source of Truth，支持任意多跳 Text → Tool(s) → Text → Tool(s) → Text 原地交错呈现；
 * 3. 非阻塞流式驱动（internalToolExecutionEnabled=false + .publishOn(sseScheduler) + dagWorkerExecutor 并发执行工具），
 *    零 Netty EventLoop 阻塞、零线程池等待死锁，并发工具按序同步宣告后并行回填；
 * 4. 原子 Turn 多轮记忆 + 历史工具微压缩（Micro-compaction）+ 原子单元预算裁剪 + 会话级法条引用溯源校验（Citation Grounding Audit）。
 */
@Slf4j
@Service
public class SmartQaService {

    private static final int MAX_MEMORY_TURNS = 5;
    private static final int MAX_AGENT_STEPS = 5;

    private final ChatModel chatModel;
    private final ObjectProvider<ToolCallbackProvider> mcpToolProvider;
    private final BudgetAndDisclaimerAdvisor budgetAndDisclaimerAdvisor;
    private final PromptTemplateProvider promptProvider;
    private final AiServerProperties serverProps;
    private final GpuQuotaDebounceService quotaDebounceService;
    private final RedissonClient redissonClient;
    private final Scheduler sseScheduler;
    private final ExecutorService dagWorkerExecutor;
    private final ObjectMapper objectMapper;

    public SmartQaService(ChatModel chatModel,
                          ObjectProvider<ToolCallbackProvider> mcpToolProvider,
                          BudgetAndDisclaimerAdvisor budgetAndDisclaimerAdvisor,
                          PromptTemplateProvider promptProvider,
                          AiServerProperties serverProps,
                          GpuQuotaDebounceService quotaDebounceService,
                          RedissonClient redissonClient,
                          @Qualifier("sseScheduler") Scheduler sseScheduler,
                          @Qualifier("dagWorkerExecutor") ExecutorService dagWorkerExecutor,
                          ObjectMapper objectMapper) {
        this.chatModel = chatModel;
        this.mcpToolProvider = mcpToolProvider;
        this.budgetAndDisclaimerAdvisor = budgetAndDisclaimerAdvisor;
        this.promptProvider = promptProvider;
        this.serverProps = serverProps;
        this.quotaDebounceService = quotaDebounceService;
        this.redissonClient = redissonClient;
        this.sseScheduler = sseScheduler;
        this.dagWorkerExecutor = dagWorkerExecutor;
        this.objectMapper = objectMapper;
    }

    private final Map<String, TurnState> activeStreams = new ConcurrentHashMap<>();
    private final Map<String, SessionMemoryState> sessionMemory = new ConcurrentHashMap<>();

    private record TurnHistory(List<Message> messages) {
    }

    private static final class SessionMemoryState {
        final Deque<TurnHistory> turns = new ConcurrentLinkedDeque<>();
        final Set<String> verifiedLawKeys = ConcurrentHashMap.newKeySet();
        volatile boolean everCalledLawTool = false;

        List<Message> flattenHistory() {
            List<Message> out = new ArrayList<>();
            for (TurnHistory t : turns) {
                out.addAll(t.messages());
            }
            return out;
        }

        void appendTurn(List<Message> compactedTurnMessages, Set<String> newLawKeys, boolean lawToolCalled) {
            if (compactedTurnMessages != null && !compactedTurnMessages.isEmpty()) {
                turns.addLast(new TurnHistory(List.copyOf(compactedTurnMessages)));
                while (turns.size() > MAX_MEMORY_TURNS) {
                    turns.pollFirst();
                }
            }
            if (newLawKeys != null && !newLawKeys.isEmpty()) {
                verifiedLawKeys.addAll(newLawKeys);
            }
            if (lawToolCalled) {
                everCalledLawTool = true;
            }
        }
    }

    private final class TurnState {
        final String streamId;
        final String sessionId;
        final QaStreamRequest req;
        final SseEmitter emitter;
        final String qaPermit;
        final long turnStartMs;
        final SessionMemoryState sessionState;
        final ToolCallback[] scopedMcpTools;
        final Map<String, ToolCallback> toolByName;
        final ToolContext toolContext;
        final List<Message> turnMessages;
        final List<Message> compactedTurnMessages = new ArrayList<>();
        final Object emitterLock = new Object();
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final AtomicBoolean finished = new AtomicBoolean(false);
        final AtomicReference<Disposable> activeDisposable = new AtomicReference<>();
        final AtomicLong firstVisibleMs = new AtomicLong(-1L);
        final AtomicInteger blockSeq = new AtomicInteger(0);
        final Set<String> seenToolSignatures = new HashSet<>();
        final List<String> calledTools = new ArrayList<>();
        final List<Map<String, Object>> retrievedLaws = new ArrayList<>();
        final Set<String> turnVerifiedLawKeys = new HashSet<>();
        final StringBuilder fullTurnTextBuf = new StringBuilder();
        volatile boolean lawToolCalled = false;
        volatile boolean disableToolsNextStep = false;

        TurnState(String streamId,
                  String sessionId,
                  QaStreamRequest req,
                  SseEmitter emitter,
                  String qaPermit,
                  long turnStartMs,
                  SessionMemoryState sessionState,
                  ToolCallback[] scopedMcpTools,
                  Map<String, ToolCallback> toolByName,
                  ToolContext toolContext,
                  List<Message> turnMessages) {
            this.streamId = streamId;
            this.sessionId = sessionId;
            this.req = req;
            this.emitter = emitter;
            this.qaPermit = qaPermit;
            this.turnStartMs = turnStartMs;
            this.sessionState = sessionState;
            this.scopedMcpTools = scopedMcpTools;
            this.toolByName = toolByName;
            this.toolContext = toolContext;
            this.turnMessages = turnMessages;
            this.compactedTurnMessages.add(new UserMessage(req.getQuestion()));
        }

        void markFirstVisible() {
            firstVisibleMs.compareAndSet(-1L, System.currentTimeMillis() - turnStartMs);
        }

        void cancel() {
            cancelled.set(true);
            Disposable d = activeDisposable.getAndSet(null);
            if (d != null && !d.isDisposed()) {
                d.dispose();
            }
            cleanup();
        }

        void cleanup() {
            if (finished.compareAndSet(false, true)) {
                activeStreams.remove(streamId);
                quotaDebounceService.releaseQaPermit(qaPermit);
            }
        }
    }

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
        long turnStartMs = System.currentTimeMillis();
        SseEmitter emitter = new SseEmitter(180_000L);
        String streamId = "QA_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String sessionId = (req.getSessionId() == null || req.getSessionId().isBlank()) ? streamId : req.getSessionId();

        PolicePrincipal principal = PoliceContextHolder.getPrincipal();
        String rawJwt = PoliceContextHolder.getRawJwt();

        String qaPermit = quotaDebounceService.tryAcquireQaPermit();
        if (qaPermit == null) {
            sendEventQuietly(emitter, "error", Map.of("message", "当前智能问答并发已满，请稍后重试"));
            emitter.complete();
            return emitter;
        }

        ToolCallback[] scopedMcpTools = buildScopedMcpTools();
        Map<String, ToolCallback> toolByName = new LinkedHashMap<>();
        for (ToolCallback cb : scopedMcpTools) {
            toolByName.put(cb.getToolDefinition().name(), cb);
        }

        SessionMemoryState sessionState = sessionMemory.computeIfAbsent(sessionId, k -> new SessionMemoryState());
        String systemPrompt = buildQaSystemPrompt(req, principal);
        List<Message> turnMessages = new ArrayList<>();
        turnMessages.add(new SystemMessage(systemPrompt));
        turnMessages.addAll(sessionState.flattenHistory());
        turnMessages.add(new UserMessage(req.getQuestion()));

        ToolContext toolContext = new ToolContext(Map.of(
                JwtScopedToolCallback.CTX_JWT, rawJwt == null ? "" : rawJwt,
                JwtScopedToolCallback.CTX_PRINCIPAL, principal == null ? "" : principal
        ));

        TurnState state = new TurnState(
                streamId, sessionId, req, emitter, qaPermit, turnStartMs, sessionState,
                scopedMcpTools, toolByName, toolContext, turnMessages
        );
        activeStreams.put(streamId, state);
        emitter.onCompletion(() -> cancelLocalStream(streamId));
        emitter.onTimeout(() -> cancelLocalStream(streamId));

        sseScheduler.schedule(() -> {
            if (state.cancelled.get()) {
                return;
            }
            sendEvent(state, "turn_start", Map.of(
                    "streamId", streamId,
                    "sessionId", sessionId,
                    "authorizedUser", principal == null ? "" : principal.userName() + "(" + principal.orgName() + ")",
                    "mcpToolsLoaded", scopedMcpTools.length
            ));
            executeStep(state, 1);
        });

        return emitter;
    }

    private void executeStep(TurnState state, int step) {
        if (state.cancelled.get()) {
            return;
        }
        long stepStartMs = System.currentTimeMillis();

        boolean allowToolsThisStep = !state.disableToolsNextStep
                && state.scopedMcpTools.length > 0
                && step < MAX_AGENT_STEPS;
        OpenAiChatOptions.Builder optBuilder = OpenAiChatOptions.builder()
                .model(serverProps.getLlm().getReasoningModel())
                .extraBody(Map.of("enable_thinking", false))
                .httpHeaders(Map.of("X-Case-Affinity", state.req.getCaseId() == null ? "QA_GENERAL" : state.req.getCaseId()))
                .temperature(0.1)
                .internalToolExecutionEnabled(false);
        if (allowToolsThisStep) {
            optBuilder.toolCallbacks(state.scopedMcpTools);
        }

        Prompt rawStepPrompt = new Prompt(new ArrayList<>(state.turnMessages), optBuilder.build());
        Prompt budgetedPrompt = budgetAndDisclaimerAdvisor.enforceBudget(rawStepPrompt);

        AtomicReference<ChatResponse> aggregatedRef = new AtomicReference<>();
        StringBuilder stepTextBuf = new StringBuilder();
        AtomicReference<String> openedTextBlockId = new AtomicReference<>(null);
        AtomicLong textBlockOpenedMs = new AtomicLong(stepStartMs);

        Flux<ChatResponse> stepFlux = new MessageAggregator()
                .aggregate(chatModel.stream(budgetedPrompt), aggregatedRef::set)
                .publishOn(sseScheduler);

        Disposable disposable = stepFlux.subscribe(
                chunk -> {
                    if (state.cancelled.get()) {
                        return;
                    }
                    if (chunk == null || chunk.getResults().isEmpty()) {
                        return;
                    }
                    Generation gen = chunk.getResult();
                    String text = gen.getOutput().getText();
                    if (text != null && !text.isEmpty()) {
                        // Lazy Open：仅在真正吐出首个非空文本增量时开启本步 TextBlock，彻底消灭空占位块
                        String blockId = openedTextBlockId.get();
                        if (blockId == null) {
                            blockId = "txt_" + state.blockSeq.incrementAndGet();
                            openedTextBlockId.set(blockId);
                            textBlockOpenedMs.set(System.currentTimeMillis());
                            state.markFirstVisible();
                            sendEvent(state, "block_start", Map.of(
                                    "blockId", blockId,
                                    "type", "text",
                                    "step", step
                            ));
                        }
                        stepTextBuf.append(text);
                        sendEvent(state, "block_delta", Map.of(
                                "blockId", blockId,
                                "delta", text
                        ));
                    }
                },
                err -> {
                    if (state.cancelled.get()) {
                        return;
                    }
                    log.warn("QA stream {} step {} failed: {}", state.streamId, step, err.getMessage());
                    sendEvent(state, "error", Map.of("message", "模型流式响应异常: " + err.getMessage()));
                    completeEmitterQuietly(state.emitter);
                    state.cleanup();
                },
                () -> onStepStreamComplete(
                        state, step, stepStartMs, allowToolsThisStep,
                        aggregatedRef.get(), stepTextBuf.toString(),
                        openedTextBlockId.get(), textBlockOpenedMs.get()
                )
        );
        state.activeDisposable.set(disposable);
    }

    private void onStepStreamComplete(TurnState state,
                                      int step,
                                      long stepStartMs,
                                      boolean allowToolsThisStep,
                                      ChatResponse aggregated,
                                      String streamedText,
                                      String openedTextBlockId,
                                      long textBlockOpenedMs) {
        if (state.cancelled.get()) {
            return;
        }
        state.activeDisposable.set(null);
        boolean hasToolCalls = allowToolsThisStep && aggregated != null && aggregated.hasToolCalls();

        String effectiveText = streamedText;
        if (!hasToolCalls && effectiveText.isBlank() && aggregated != null && !aggregated.getResults().isEmpty()) {
            String fallbackText = aggregated.getResult().getOutput().getText();
            if (fallbackText != null && !fallbackText.isEmpty()) {
                effectiveText = fallbackText;
                if (openedTextBlockId == null) {
                    openedTextBlockId = "txt_" + state.blockSeq.incrementAndGet();
                    textBlockOpenedMs = System.currentTimeMillis();
                    state.markFirstVisible();
                    sendEvent(state, "block_start", Map.of(
                            "blockId", openedTextBlockId,
                            "type", "text",
                            "step", step
                    ));
                }
                sendEvent(state, "block_delta", Map.of(
                        "blockId", openedTextBlockId,
                        "delta", effectiveText
                ));
            }
        }

        if (openedTextBlockId != null) {
            sendEvent(state, "block_stop", Map.of(
                    "blockId", openedTextBlockId,
                    "durationMs", Math.max(0L, System.currentTimeMillis() - textBlockOpenedMs)
            ));
        }
        if (!effectiveText.isEmpty()) {
            if (!state.fullTurnTextBuf.isEmpty()) {
                state.fullTurnTextBuf.append('\n');
            }
            state.fullTurnTextBuf.append(effectiveText);
        }

        if (!hasToolCalls) {
            // 终结步：执行确定性会话级法条引用溯源审计，作为结构化 compliance 返回（不拼入正文或记忆）
            Set<String> allSessionVerifiedLaws = new HashSet<>(state.sessionState.verifiedLawKeys);
            allSessionVerifiedLaws.addAll(state.turnVerifiedLawKeys);
            boolean anyLawToolInSession = state.lawToolCalled || state.sessionState.everCalledLawTool;

            BudgetAndDisclaimerAdvisor.ComplianceAudit compliance = budgetAndDisclaimerAdvisor.auditCompliance(
                    state.fullTurnTextBuf.toString(),
                    state.lawToolCalled,
                    state.retrievedLaws,
                    allSessionVerifiedLaws,
                    anyLawToolInSession
            );

            if (!effectiveText.isBlank()) {
                state.compactedTurnMessages.add(new AssistantMessage(effectiveText));
                state.sessionState.appendTurn(
                        state.compactedTurnMessages,
                        state.turnVerifiedLawKeys,
                        state.lawToolCalled
                );
            }

            long totalMs = System.currentTimeMillis() - state.turnStartMs;
            long firstMs = state.firstVisibleMs.get();
            Map<String, Object> donePayload = new LinkedHashMap<>();
            donePayload.put("streamId", state.streamId);
            donePayload.put("length", state.fullTurnTextBuf.length());
            donePayload.put("steps", step);
            donePayload.put("toolCallCount", state.calledTools.size());
            donePayload.put("totalMs", totalMs);
            donePayload.put("firstTokenMs", firstMs >= 0 ? firstMs : totalMs);
            donePayload.put("lawToolCalled", state.lawToolCalled);
            donePayload.put("calledTools", state.calledTools);
            donePayload.put("retrievedLaws", state.retrievedLaws);
            donePayload.put("compliance", compliance.toMap());
            sendEvent(state, "turn_done", donePayload);
            completeEmitterQuietly(state.emitter);
            state.cleanup();
            return;
        }

        AssistantMessage rawAssistant = aggregated.getResult().getOutput();
        List<AssistantMessage.ToolCall> normalizedToolCalls = normalizeToolCalls(rawAssistant.getToolCalls(), step);

        // Loop Guard（对标 dsh-agent-loop-guard）：拦截重复空转工具调用，切入最终收口步
        boolean allDuplicate = true;
        for (AssistantMessage.ToolCall tc : normalizedToolCalls) {
            if (state.seenToolSignatures.add(AgentHarnessSupport.toolCallSignature(tc))) {
                allDuplicate = false;
            }
        }
        if (allDuplicate) {
            log.warn("QA stream {} step {} triggered Loop Guard (duplicate tool calls), forcing final synthesis.",
                    state.streamId, step);
            state.disableToolsNextStep = true;
            state.turnMessages.add(new UserMessage(
                    "<system-reminder>你刚才重复调用了完全相同的工具与参数，系统已触发防循环熔断。请直接基于已获取的工具结果向民警作答；如结果为空请如实说明。</system-reminder>"
            ));
            executeStep(state, step + 1);
            return;
        }

        // 在 sseScheduler 上按模型返回顺序同步发射全部 tool_use_start，杜绝并行线程抢跑乱序
        List<ToolDispatchSpec> dispatchSpecs = new ArrayList<>(normalizedToolCalls.size());
        for (AssistantMessage.ToolCall tc : normalizedToolCalls) {
            String rawName = tc.name();
            String shortName = AgentHarnessSupport.shortToolName(rawName);
            String label = AgentHarnessSupport.toolChineseLabel(rawName);
            String argsPreview = AgentHarnessSupport.formatArgsPreview(tc.arguments(), objectMapper);
            String rawArgs = tc.arguments().isBlank() ? "{}" : tc.arguments();

            state.markFirstVisible();
            Map<String, Object> callPayload = new LinkedHashMap<>();
            callPayload.put("blockId", tc.id());
            callPayload.put("step", step);
            callPayload.put("tool", shortName);
            callPayload.put("label", label);
            callPayload.put("argsPreview", argsPreview);
            callPayload.put("rawArgs", rawArgs);
            sendEvent(state, "tool_use_start", callPayload);
            dispatchSpecs.add(new ToolDispatchSpec(tc, shortName, label, rawArgs));
        }

        // 工具调用在独立工作池 dagWorkerExecutor 并发执行，绝不占死 sseScheduler 或 Netty EventLoop
        List<CompletableFuture<ToolExecutionOutcome>> futures = dispatchSpecs.stream()
                .map(spec -> CompletableFuture.supplyAsync(
                        () -> executeSingleTool(state, step, spec),
                        dagWorkerExecutor
                ))
                .toList();

        AssistantMessage faithfulAssistant = AssistantMessage.builder()
                .content(effectiveText)
                .toolCalls(normalizedToolCalls)
                .properties(Map.of())
                .build();

        CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]))
                .whenComplete((ignored, err) -> sseScheduler.schedule(() -> {
                    if (state.cancelled.get()) {
                        return;
                    }
                    if (err != null) {
                        log.warn("QA stream {} tool execution failed: {}", state.streamId, err.getMessage());
                        sendEvent(state, "error", Map.of("message", "MCP 工具并发执行异常: " + err.getMessage()));
                        completeEmitterQuietly(state.emitter);
                        state.cleanup();
                        return;
                    }

                    List<ToolResponseMessage.ToolResponse> liveResponses = new ArrayList<>(futures.size());
                    List<ToolResponseMessage.ToolResponse> compactedResponses = new ArrayList<>(futures.size());

                    for (CompletableFuture<ToolExecutionOutcome> f : futures) {
                        ToolExecutionOutcome to = f.join();
                        state.calledTools.add(to.shortName);
                        if (AgentHarnessSupport.isLawSearchTool(to.shortName)) {
                            state.lawToolCalled = true;
                            if (!to.analysis.retrievedLaws().isEmpty()) {
                                Set<String> seenParentIds = new HashSet<>();
                                for (Map<String, Object> existing : state.retrievedLaws) {
                                    seenParentIds.add(String.valueOf(existing.getOrDefault("parentId", "")));
                                }
                                for (Map<String, Object> law : to.analysis.retrievedLaws()) {
                                    String pid = String.valueOf(law.getOrDefault("parentId", ""));
                                    if (pid.isEmpty() || seenParentIds.add(pid)) {
                                        state.retrievedLaws.add(law);
                                    }
                                    String key = BudgetAndDisclaimerAdvisor.canonicalLawKey(
                                            String.valueOf(law.getOrDefault("lawName", "")),
                                            String.valueOf(law.getOrDefault("articleNo", ""))
                                    );
                                    if (!key.isEmpty()) {
                                        state.turnVerifiedLawKeys.add(key);
                                    }
                                }
                            }
                        }
                        String livePayload = AgentHarnessSupport.attachSystemReminder(
                                to.rawResult, to.analysis.systemReminder()
                        );
                        String compactedPayload = AgentHarnessSupport.compactToolResultForMemory(
                                to.rawName, to.rawResult, to.analysis, objectMapper
                        );
                        liveResponses.add(new ToolResponseMessage.ToolResponse(to.callId, to.rawName, livePayload));
                        compactedResponses.add(new ToolResponseMessage.ToolResponse(to.callId, to.rawName, compactedPayload));
                    }

                    // Single Source of Truth：前后端与上下文忠实一致；当前 Turn 用完整载荷 + reminder，记忆用微压缩载荷
                    state.turnMessages.add(faithfulAssistant);
                    state.turnMessages.add(ToolResponseMessage.builder().responses(liveResponses).build());
                    state.compactedTurnMessages.add(faithfulAssistant);
                    state.compactedTurnMessages.add(ToolResponseMessage.builder().responses(compactedResponses).build());

                    log.debug("QA stream {} step {} completed {} tool(s) in {}ms, entering step {}.",
                            state.streamId, step, futures.size(), System.currentTimeMillis() - stepStartMs, step + 1);
                    executeStep(state, step + 1);
                }));
    }

    private List<AssistantMessage.ToolCall> normalizeToolCalls(List<AssistantMessage.ToolCall> rawCalls, int step) {
        List<AssistantMessage.ToolCall> out = new ArrayList<>(rawCalls.size());
        Set<String> usedIds = new HashSet<>();
        for (int i = 0; i < rawCalls.size(); i++) {
            AssistantMessage.ToolCall tc = rawCalls.get(i);
            String id = tc.id();
            if (id.isBlank() || !usedIds.add(id)) {
                id = "call_s" + step + "_" + (i + 1);
                usedIds.add(id);
            }
            String type = tc.type().isBlank() ? "function" : tc.type();
            out.add(new AssistantMessage.ToolCall(id, type, tc.name(), tc.arguments()));
        }
        return out;
    }

    private record ToolDispatchSpec(AssistantMessage.ToolCall toolCall,
                                    String shortName,
                                    String label,
                                    String rawArgs) {
    }

    private record ToolExecutionOutcome(String callId,
                                        String rawName,
                                        String shortName,
                                        String rawResult,
                                        AgentHarnessSupport.ToolResultAnalysis analysis) {
    }

    private ToolExecutionOutcome executeSingleTool(TurnState state, int step, ToolDispatchSpec spec) {
        AssistantMessage.ToolCall tc = spec.toolCall();
        String rawName = tc.name();
        long t0 = System.currentTimeMillis();
        String rawResult;
        ToolCallback callback = findToolCallback(rawName, state.toolByName);
        if (callback == null) {
            rawResult = "{\"error\":\"未找到已注册的 MCP 工具: " + rawName + "\"}";
        } else {
            try {
                rawResult = callback.call(spec.rawArgs(), state.toolContext);
            } catch (Exception e) {
                log.warn("MCP tool {} execution failed: {}", rawName, e.getMessage());
                String safeMsg = e.getMessage() == null
                        ? e.getClass().getSimpleName()
                        : e.getMessage().replace("\"", "'");
                rawResult = "{\"error\":\"工具调用异常: " + safeMsg + "\"}";
            }
        }
        long durationMs = System.currentTimeMillis() - t0;

        AgentHarnessSupport.ToolResultAnalysis analysis = AgentHarnessSupport.analyzeToolResult(
                rawName, rawResult, objectMapper
        );
        String cleanDisplayJson = AgentHarnessSupport.unwrapMcpTextContent(rawResult, objectMapper);

        Map<String, Object> resultPayload = new LinkedHashMap<>();
        resultPayload.put("blockId", tc.id());
        resultPayload.put("step", step);
        resultPayload.put("tool", spec.shortName());
        resultPayload.put("label", spec.label());
        resultPayload.put("durationMs", durationMs);
        resultPayload.put("status", analysis.status());
        resultPayload.put("summary", analysis.summary());
        resultPayload.put("rawResult", cleanDisplayJson);
        sendEvent(state, "tool_use_result", resultPayload);

        return new ToolExecutionOutcome(tc.id(), rawName, spec.shortName(), rawResult, analysis);
    }

    private ToolCallback findToolCallback(String requestedName, Map<String, ToolCallback> toolByName) {
        if (requestedName == null) {
            return null;
        }
        ToolCallback exact = toolByName.get(requestedName);
        if (exact != null) {
            return exact;
        }
        String targetShort = AgentHarnessSupport.shortToolName(requestedName);
        for (Map.Entry<String, ToolCallback> e : toolByName.entrySet()) {
            if (AgentHarnessSupport.shortToolName(e.getKey()).equals(targetShort)) {
                return e.getValue();
            }
        }
        return null;
    }

    public Map<String, Object> stopStream(String streamId) {
        boolean localStopped = cancelLocalStream(streamId);
        if (!localStopped) {
            redissonClient.getTopic(LexGuardConstants.REDIS_TOPIC_QA_STOP).publish(streamId);
        }
        return Map.of("streamId", streamId, "localStopped", localStopped, "broadcasted", !localStopped);
    }

    private boolean cancelLocalStream(String streamId) {
        if (streamId == null) {
            return false;
        }
        TurnState state = activeStreams.remove(streamId);
        if (state != null && !state.cancelled.get()) {
            state.cancel();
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

    /**
     * Progressive Disclosure（按需拉取）：
     * 仅向系统提示注入当前用户身份与界面当前选中的案件编号（纯上下文指针，不含任何涉密案情正文，也不泄露底层微服务端口）；
     * 所有案情、笔录、图谱、办案区状态与法条均按需通过已注册工具实时查询。
     */
    private String buildQaSystemPrompt(QaStreamRequest req, PolicePrincipal principal) {
        String userInfo = principal == null
                ? ""
                : "当前登录民警：" + principal.userName() + "（" + principal.orgName() + "）。";

        String caseCtx = (req.getCaseId() != null && !req.getCaseId().isBlank())
                ? "当前界面选中的焦点案件编号：" + req.getCaseId().trim()
                + "（仅代表用户当前打开的界面焦点，不代表每次提问都指向该案）。"
                : "当前界面未选中特定焦点案件。";

        return promptProvider.render("QA_SYSTEM_PROMPT", Map.of(
                "userInfo", userInfo,
                "caseContext", caseCtx
        )).trim();
    }

    private void sendEvent(TurnState state, String name, Object data) {
        synchronized (state.emitterLock) {
            sendEventQuietly(state.emitter, name, data);
        }
    }

    private void sendEventQuietly(SseEmitter emitter, String name, Object data) {
        try {
            emitter.send(SseEmitter.event().name(name).data(data));
        } catch (Exception ignored) {
        }
    }

    private void completeEmitterQuietly(SseEmitter emitter) {
        try {
            emitter.complete();
        } catch (Exception ignored) {
        }
    }
}
