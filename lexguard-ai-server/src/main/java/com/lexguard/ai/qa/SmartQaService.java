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
 * 1. Progressive Disclosure（按需拉取）：System Prompt 仅注入民警身份与焦点案件 ID，绝不绕过业务中台 ABAC 预灌案情摘要，
 *    所有案情、笔录、图谱、办案区状态与法条均 100% 经纯薄 MCP 网关实时查证；
 * 2. 统一交错块流 SSE 协议（turn_start / block_start[lazy] / block_delta / block_stop / tool_use_start / tool_use_result / turn_done），
 *    前后端与上下文严格 Single Source of Truth，支持任意多跳 Text → Tool(s) → Text → Tool(s) → Text 原地交错呈现；
 * 3. 非阻塞流式驱动（internalToolExecutionEnabled=false + .publishOn(sseScheduler) + dagWorkerExecutor 并发执行工具），
 *    零 Netty EventLoop 阻塞、零线程池等待死锁，并发工具按序同步宣告后并行回填；
 * 4. 原子 Turn 多轮记忆 + 历史工具微压缩（Micro-compaction）+ 原子单元预算裁剪 + 会话级法条引用溯源校验（Citation Grounding Audit）。
 */
@Slf4j
@Service
public class SmartQaService {

    /** 单会话在内存中最多保留的完整问答回合数（按整轮原子 FIFO 淘汰，防止长对话无限膨胀） */
    private static final int MAX_MEMORY_TURNS = 5;
    /** 单次问答允许的最大「推理 -> 工具调用」循环跳数（到达上限时禁用工具，强制进入最终文本收口步） */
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

    /** 本机正在执行中的活跃问答流映射表（streamId -> TurnState），用于本地或跨节点主动停止与资源清理 */
    private final Map<String, TurnState> activeStreams = new ConcurrentHashMap<>();
    /** 按 sessionId 隔离的多轮会话记忆表（存储微压缩后的原子 Turn 历史与会话级已核验法条白名单） */
    private final Map<String, SessionMemoryState> sessionMemory = new ConcurrentHashMap<>();

    /** 单个完整问答回合的微压缩消息快照（User -> [Assistant(toolCalls) + ToolResponse]* -> Assistant） */
    private record TurnHistory(List<Message> messages) {
    }

    /**
     * 单会话跨轮状态容器：
     * <ul>
     *     <li>{@code turns}：按整轮原子入队/淘汰的最近 {@value #MAX_MEMORY_TURNS} 轮微压缩对话历史；</li>
     *     <li>{@code verifiedLawKeys}：本会话历次经 {@code searchActiveLaws} 真实召回的归一化法条键集合（如 {@code 刑法#303}），
     *         供后续轮次对话回顾复述法条时零误报通过溯源审计；</li>
     *     <li>{@code everCalledLawTool}：标记本会话是否曾触发过法条检索。</li>
     * </ul>
     */
    private static final class SessionMemoryState {
        final Deque<TurnHistory> turns = new ConcurrentLinkedDeque<>();
        final Set<String> verifiedLawKeys = ConcurrentHashMap.newKeySet();
        volatile boolean everCalledLawTool = false;

        /** 将保留的多轮原子记忆按时间顺序展平为模型消息列表 */
        List<Message> flattenHistory() {
            List<Message> out = new ArrayList<>();
            for (TurnHistory t : turns) {
                out.addAll(t.messages());
            }
            return out;
        }

        /** 回合正常结束后原子落库本轮微压缩历史，并合并本轮新核验的法条白名单 */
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

    /**
     * 单次流式问答（一个 Turn）的全生命周期状态机上下文。
     * <p>
     * 核心双轨设计：
     * <ul>
     *     <li>{@code turnMessages}：当前回合发往下一跳 LLM 的活体上下文，工具响应保留完整原文 + 紧贴的 {@code <system-reminder>}；</li>
     *     <li>{@code compactedTurnMessages}：专供回合结束后写入 {@link SessionMemoryState} 的微压缩副本，剥离临时 reminder 并压缩超长 JSON。</li>
     * </ul>
     */
    private final class TurnState {
        final String streamId;
        final String sessionId;
        final QaStreamRequest req;
        final SseEmitter emitter;
        /** 本次问答占用的分布式 GPU 配额租约凭证，终结或中止时必须幂等归还 */
        final String qaPermit;
        final long turnStartMs;
        final SessionMemoryState sessionState;
        /** 已套上 {@link JwtScopedToolCallback} 安全装饰器的本轮 MCP 工具数组及按名称快速索引 */
        final ToolCallback[] scopedMcpTools;
        final Map<String, ToolCallback> toolByName;
        /** 携带当前民警 rawJwt 与 principal 的不可变上下文，在并发工作线程执行工具时透传身份 */
        final ToolContext toolContext;
        final List<Message> turnMessages;
        final List<Message> compactedTurnMessages = new ArrayList<>();
        /** 串行化 {@code SseEmitter.send} 的互斥锁，防止并发工具回调线程与 sseScheduler 线程同时写 SSE 抛异常 */
        final Object emitterLock = new Object();
        /** 主动停止/连接断开标志，各异步回调入口先检查该标志实现快速短路 */
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        /** CAS 幂等清理守卫，确保 {@code activeStreams} 移除与配额释放仅执行一次 */
        final AtomicBoolean finished = new AtomicBoolean(false);
        /** 当前推理步正在订阅的 Reactor 流句柄，停止生成时通过 {@code dispose()} 立即掐断上游 HTTP 流 */
        final AtomicReference<Disposable> activeDisposable = new AtomicReference<>();
        /** 首个可见内容（首个文本增量或首个工具调用卡片）到达耗时（TTFT 毫秒） */
        final AtomicLong firstVisibleMs = new AtomicLong(-1L);
        /** 交错文本块自增序号（生成 {@code txt_1}、{@code txt_2}...） */
        final AtomicInteger blockSeq = new AtomicInteger(0);
        /** Loop Guard 去重集合：记录本 Turn 已出现过的工具调用规范签名，拦截无进展重复空转 */
        final Set<String> seenToolSignatures = new HashSet<>();
        /** 本 Turn 实际调用过的工具短名轨迹（随 {@code turn_done} 上报） */
        final List<String> calledTools = new ArrayList<>();
        /** 本 Turn 经 {@code searchActiveLaws} 召回并去重后的权威法条卡片（供前端来源抽屉展示） */
        final List<Map<String, Object>> retrievedLaws = new ArrayList<>();
        /** 本 Turn 新核验通过的归一化法条键集合（终结步合并至会话白名单） */
        final Set<String> turnVerifiedLawKeys = new HashSet<>();
        /** 拼接本 Turn 所有步输出的正文文本，供终结步执行确定性引用溯源审计 */
        final StringBuilder fullTurnTextBuf = new StringBuilder();
        /** 本 Turn 是否调用过法条检索工具 */
        volatile boolean lawToolCalled = false;
        /** Loop Guard 熔断标记：置为 {@code true} 后下一步强制关闭工具，要求模型直接文本收口 */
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

        /** 仅在首次产出可见文本或工具卡片时记录 TTFT */
        void markFirstVisible() {
            firstVisibleMs.compareAndSet(-1L, System.currentTimeMillis() - turnStartMs);
        }

        /** 主动中止当前流：置位取消标志 -> 销毁上游 LLM 流订阅 -> 幂等释放配额 */
        void cancel() {
            cancelled.set(true);
            Disposable d = activeDisposable.getAndSet(null);
            if (d != null && !d.isDisposed()) {
                d.dispose();
            }
            cleanup();
        }

        /** 幂等清理本机活跃流映射并归还分布式问答配额 */
        void cleanup() {
            if (finished.compareAndSet(false, true)) {
                activeStreams.remove(streamId);
                quotaDebounceService.releaseQaPermit(qaPermit);
            }
        }
    }

    /** 前端智能问答流式请求 DTO（{@code POST /api/qa/stream}） */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class QaStreamRequest {
        /** 会话 ID（为空时自动以本次 {@code streamId} 开启新会话） */
        private String sessionId;
        /** 当前前端工作台焦点案件编号（仅作为上下文指针注入 Prompt，不代表强绑定查询该案） */
        private String caseId;
        /** 当前打开的笔录文书 ID（可选） */
        private String documentId;
        /** 民警本轮自然语言提问 */
        private String question;
    }

    /**
     * 启动时订阅 Redisson 集群广播主题 {@code REDIS_TOPIC_QA_STOP}：
     * 多实例部署下，即便 {@code /api/qa/stop} 请求被负载均衡路由到其他节点，
     * 也可通过广播通知真正持有该 {@code streamId} 的实例立即取消上游推流并释放配额。
     */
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

    /**
     * 流式智能问答的核心入口（由 {@code SmartQaController#stream} 调用）：
     * 在当前 Servlet 线程完成配额校验、身份捕获（记忆按 {@code userId:sessionId} 隔离）与上下文组装，
     * 随即切换到 {@code sseScheduler} 异步驱动 {@code runAgentStep} 多跳状态机（并发调 MCP 工具）并立即返回 {@link SseEmitter}。
     */
    public SseEmitter streamAnswer(QaStreamRequest req) {
        long turnStartMs = System.currentTimeMillis();
        SseEmitter emitter = new SseEmitter(180_000L);
        String streamId = "QA_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String sessionId = (req.getSessionId() == null || req.getSessionId().isBlank()) ? streamId : req.getSessionId();

        // 在 Servlet 线程内立刻快照当前民警身份与原始 JWT（切换异步线程后 ThreadLocal 会清空）
        PolicePrincipal principal = PoliceContextHolder.getPrincipal();
        String rawJwt = PoliceContextHolder.getRawJwt();

        // 抢占独立 QA 并发配额，满载时快速失败提示，避免请求堆积拖垮推流
        String qaPermit = quotaDebounceService.tryAcquireQaPermit();
        if (qaPermit == null) {
            sendEventQuietly(emitter, "error", Map.of("message", "当前智能问答并发已满，请稍后重试"));
            emitter.complete();
            return emitter;
        }

        // 加载已发现的 MCP 网关工具，并统一套上 JwtScopedToolCallback 实现跨线程 JWT 绑定
        ToolCallback[] scopedMcpTools = buildScopedMcpTools();
        Map<String, ToolCallback> toolByName = new LinkedHashMap<>();
        for (ToolCallback cb : scopedMcpTools) {
            toolByName.put(cb.getToolDefinition().name(), cb);
        }

        // 拼装本轮完整初始上下文：System Prompt（仅身份与焦点指针）+ 历史微压缩回合 + 本轮提问
        // 记忆键强制绑定 principal.userId()，防止同一浏览器切换高低权限民警身份时发生跨用户会话记忆串号越权
        String memoryKey = (principal == null ? "ANON" : principal.userId()) + ":" + sessionId;
        SessionMemoryState sessionState = sessionMemory.computeIfAbsent(memoryKey, k -> new SessionMemoryState());
        String systemPrompt = buildQaSystemPrompt(req, principal);
        List<Message> turnMessages = new ArrayList<>();
        turnMessages.add(new SystemMessage(systemPrompt));
        turnMessages.addAll(sessionState.flattenHistory());
        turnMessages.add(new UserMessage(req.getQuestion()));

        // 将身份信息固化进 ToolContext，供后续并发工作线程中的 JwtScopedToolCallback 还原至 ThreadLocal
        ToolContext toolContext = new ToolContext(Map.of(
                JwtScopedToolCallback.CTX_JWT, rawJwt == null ? "" : rawJwt,
                JwtScopedToolCallback.CTX_PRINCIPAL, principal == null ? "" : principal
        ));

        TurnState state = new TurnState(
                streamId, sessionId, req, emitter, qaPermit, turnStartMs, sessionState,
                scopedMcpTools, toolByName, toolContext, turnMessages
        );
        activeStreams.put(streamId, state);
        // 客户端主动断开或连接超时时，立即级联中止上游流并归还配额
        emitter.onCompletion(() -> cancelLocalStream(streamId));
        emitter.onTimeout(() -> cancelLocalStream(streamId));

        // 交由专用 sseScheduler 发射 turn_start 并启动第 1 跳，绝不阻塞 Servlet 容器线程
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

    /**
     * 执行单跳非阻塞流式推理（Step N）：
     * <ol>
     *     <li>按步数上限与 Loop Guard 熔断标记决定是否开放 MCP 工具；</li>
     *     <li>显式设置 {@code internalToolExecutionEnabled(false)} 接管工具执行循环，并执行原子单元上下文预算裁剪；</li>
     *     <li>使用 {@link MessageAggregator} 在流式吐字的同时聚合成完整 {@link ChatResponse}（保留完整 {@code toolCalls}），
     *         经 {@code .publishOn(sseScheduler)} 脱离 Netty EventLoop；</li>
     *     <li>采用 Lazy {@code block_start}：仅当本步确实产出首个非空文本增量时才开启文本块，彻底消除空文本占位块。</li>
     * </ol>
     */
    private void executeStep(TurnState state, int step) {
        if (state.cancelled.get()) {
            return;
        }
        long stepStartMs = System.currentTimeMillis();

        // 到达最大步数或已被 Loop Guard 熔断时禁用工具，强制模型基于已有事实做最终文本收口
        boolean allowToolsThisStep = !state.disableToolsNextStep
                && state.scopedMcpTools.length > 0
                && step < MAX_AGENT_STEPS;
        OpenAiChatOptions.Builder optBuilder = OpenAiChatOptions.builder()
                .model(serverProps.getLlm().getReasoningModel())
                .extraBody(Map.of("enable_thinking", false))
                .httpHeaders(Map.of("X-Case-Affinity", state.req.getCaseId() == null ? "QA_GENERAL" : state.req.getCaseId()))
                .temperature(0.1)
                // 关键配置：关闭 Spring AI 内部黑盒工具自动循环，由本 Agent Harness 自主编排流式交错块与并发工具
                .internalToolExecutionEnabled(false);
        if (allowToolsThisStep) {
            optBuilder.toolCallbacks(state.scopedMcpTools);
        }

        // 发往模型前执行原子单元预算裁剪，保证不超长且绝不拆散 assistant(tool_calls) 与 tool_result 配对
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

    /**
     * 单步 LLM 流式输出完毕后的状态机分发器：
     * <ul>
     *     <li><b>无工具调用（终结步）</b>：关闭文本块 -> 合并会话法条白名单并执行确定性引用溯源审计 -> 原子写入微压缩多轮记忆 -> 推送 {@code turn_done} 并清理配额；</li>
     *     <li><b>有工具调用（派发步）</b>：规范化 {@code tool_call_id} -> 执行 Loop Guard 查重熔断 -> 在 {@code sseScheduler} 同步有序宣告全部 {@code tool_use_start}
     *         -> 派发至 {@code dagWorkerExecutor} 并行执行工具 -> 全量归集后双轨追加 live/compacted 消息并步进 Step N+1。</li>
     * </ul>
     */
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

        // 兜底补推：若兼容网关未按增量吐文本而仅在聚合帧返回完整文本，在此补发 block_start + block_delta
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

    /**
     * 规范化模型返回的工具调用列表：
     * 补齐部分模型或兼容代理偶发缺失/重复的 {@code tool_call_id} 及缺省 {@code type="function"}，
     * 确保后续回传的 {@code AssistantMessage(toolCalls)} 与 {@code ToolResponseMessage} 严格满足 OpenAI 协议配对要求。
     */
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

    /** 并发工具派发规格：在 {@code sseScheduler} 同步宣告阶段预解析好短名、中文标签与标准入参，供工作线程直接消费 */
    private record ToolDispatchSpec(AssistantMessage.ToolCall toolCall,
                                    String shortName,
                                    String label,
                                    String rawArgs) {
    }

    /** 单个 MCP 工具在工作线程执行完毕后的归集产物（包含原始返回与语义分析结果） */
    private record ToolExecutionOutcome(String callId,
                                        String rawName,
                                        String shortName,
                                        String rawResult,
                                        AgentHarnessSupport.ToolResultAnalysis analysis) {
    }

    /**
     * 在独立工作池 {@code dagWorkerExecutor} 中执行单个 MCP 工具：
     * 1. 通过 {@link JwtScopedToolCallback} 自动绑定/清理当前民警 JWT；
     * 2. 捕获全部异常转为结构化 {@code {"error":...}} JSON，防止单工具故障中断同批其他工具或整轮对话；
     * 3. 立即解析生成摘要并推送 {@code tool_use_result} SSE 事件，使前端对应的工具卡片原地刷新完成态。
     */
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
        // 剥离 MCP TextContent 外壳供前端抽屉干净展示原始返回 JSON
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

    /** 按精确全名优先、剥离 MCP 前缀短名兜底的双阶段工具查找，兼容不同 MCP Client 命名规范 */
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

    /**
     * 停止指定问答流：先尝试终止本机活跃流，若不在当前节点则通过 Redisson {@code RTopic} 广播至集群其他实例执行跨节点停止。
     */
    public Map<String, Object> stopStream(String streamId) {
        boolean localStopped = cancelLocalStream(streamId);
        if (!localStopped) {
            redissonClient.getTopic(LexGuardConstants.REDIS_TOPIC_QA_STOP).publish(streamId);
        }
        return Map.of("streamId", streamId, "localStopped", localStopped, "broadcasted", !localStopped);
    }

    /** 查找并中止本机维护的活跃流，幂等防重复取消 */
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

    /**
     * 动态获取已发现的 MCP 工具列表，并逐一包装为 {@link JwtScopedToolCallback}。
     * 若 {@code mcp-server} 尚未启动或短暂离线，降级返回空数组（保证纯对话模式不崩溃）。
     */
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
            log.warn("MCP tools temporarily unavailable (mcp-server offline?): {}", e.getMessage());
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

    /** 通过 {@code emitterLock} 串行化多线程 SSE 写出，避免并发工具回填与流式推字竞争同一个 {@link SseEmitter} */
    private void sendEvent(TurnState state, String name, Object data) {
        synchronized (state.emitterLock) {
            sendEventQuietly(state.emitter, name, data);
        }
    }

    /** 静默发射单个 SSE 事件（吞掉客户端已提前断开导致的 IO 异常） */
    private void sendEventQuietly(SseEmitter emitter, String name, Object data) {
        try {
            emitter.send(SseEmitter.event().name(name).data(data));
        } catch (Exception ignored) {
        }
    }

    /** 静默关闭 SSE 连接 */
    private void completeEmitterQuietly(SseEmitter emitter) {
        try {
            emitter.complete();
        } catch (Exception ignored) {
        }
    }
}
