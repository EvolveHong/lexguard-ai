package com.lexguard.ai.event;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lexguard.ai.service.FourLayerOrchestrator;
import com.lexguard.common.event.InquestSavedEvent;
import com.lexguard.common.model.LexGuardConstants;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.AutoClaimResult;
import org.redisson.api.RFuture;
import org.redisson.api.RStream;
import org.redisson.api.RedissonClient;
import org.redisson.api.StreamMessageId;
import org.redisson.api.stream.StreamCreateGroupArgs;
import org.redisson.api.stream.StreamReadGroupArgs;
import org.redisson.client.codec.StringCodec;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 审讯笔录已保存事件的消费者：监听 {@code biz-server} 保存笔录后写入 Redis Stream 的事件，触发本服务的 4 层 AI 分析。
 *
 * <p>数据流：{@code biz-server}（{@code RedisStreamInquestEventPublisher} 写入 Stream）
 * → 本类后台线程拉取并反序列化 → {@link FourLayerOrchestrator#handleInquestSavedEvent} 异步执行分析。
 *
 * <p>核心可靠性保障：
 * <ol>
 *   <li><b>多副本竞争消费防重算</b>：市级多台 {@code ai-server} 节点共用同一消费者组 {@code lg-ai-pipeline}，
 *       各自持有唯一 {@code consumerName}，确保每条保存事件只被 1 台节点认领，绝不重复消耗 GPU；</li>
 *   <li><b>处理完成后手动 {@code XACK}</b>：只有当流水线执行完毕或安全合入 Redis {@code lg:pending} 防抖槽后才确认 ACK；
 *       若本机进程中途宕机，消息留在 Redis PEL（Pending Entries List）；</li>
 *   <li><b>僵尸消息自动重认领（{@code XAUTOCLAIM}）</b>：每 60s 巡检超过 180s 未 ACK 的滞留消息并自动接管重跑，
 *       实现 At-Least-Once 语义（配合下游幂等与防抖槽达成最终准确）。</li>
 * </ol>
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "lexguard.event.inquest-consumer.enabled", havingValue = "true", matchIfMissing = true)
public class InquestSavedEventConsumer {

    /** Pending 滞留消息触发自动重认领的空闲时间阈值（秒，覆盖正常深度推理周期防误抢） */
    private static final long AUTOCLAIM_IDLE_SECONDS = 180L;
    /** 消费拉取异常后的重试退避时长（毫秒），避免 Redis 短暂故障时空转刷日志 */
    private static final long POLL_ERROR_BACKOFF_MS = 2000L;

    private final RedissonClient redissonClient;
    private final ObjectMapper objectMapper;
    private final FourLayerOrchestrator orchestrator;

    private final String consumerName = "ai-" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    private final AtomicBoolean running = new AtomicBoolean(false);
    private Thread pollerThread;

    /**
     * 启动时幂等初始化 Redis Streams 消费者组，并拉起独立后台守护线程阻塞拉取事件。
     */
    @PostConstruct
    public void start() {
        ensureConsumerGroup();                                   // 消费者组不存在则创建（已存在则忽略）
        running.set(true);                                       // 标记运行中，pollLoop 据此决定是否继续
        pollerThread = new Thread(this::pollLoop, "inquest-event-consumer");
        pollerThread.setDaemon(true);                            // 守护线程：不阻止 JVM 退出
        pollerThread.start();
        log.info("Started InquestSavedEventConsumer stream={} group={} consumer={}",
                LexGuardConstants.REDIS_STREAM_INQUEST_SAVED,
                LexGuardConstants.REDIS_STREAM_INQUEST_GROUP,
                consumerName);
    }

    /**
     * 应用关闭时优雅终止轮询线程，避免线程泄露或强杀正在 ACK 的消息。
     */
    @PreDestroy
    public void stop() {
        running.set(false);
        if (pollerThread != null) {
            pollerThread.interrupt();
        }
    }

    /**
     * 每 60 秒巡检 Pending 队列：若同组其他节点崩溃留下超过 180 秒未 ACK 的事件，自动重认领并补跑分析。
     */
    @Scheduled(fixedDelay = 60_000L, initialDelay = 60_000L)
    public void recoverOrphanedPendingEvents() {
        if (!running.get()) {
            return;
        }
        try {
            RStream<String, String> stream = getStream();
            // 认领同组其他消费者已读取、但超过 180 秒仍未 ACK 的消息（说明对方节点可能宕机），最多一次 10 条
            AutoClaimResult<String, String> claimed = stream.autoClaim(
                    LexGuardConstants.REDIS_STREAM_INQUEST_GROUP,
                    consumerName,
                    AUTOCLAIM_IDLE_SECONDS,
                    TimeUnit.SECONDS,
                    StreamMessageId.MIN,
                    10
            );
            if (claimed != null && claimed.getMessages() != null && !claimed.getMessages().isEmpty()) {
                log.warn("Auto-claimed {} orphaned InquestSavedEvent(s) from PEL on consumer={}",
                        claimed.getMessages().size(), consumerName);
                // 把认领到的消息重新交给分析流程补跑
                for (Map.Entry<StreamMessageId, Map<String, String>> entry : claimed.getMessages().entrySet()) {
                    dispatchMessage(stream, entry.getKey(), entry.getValue());
                }
            }
        } catch (Exception e) {
            log.debug("PEL autoClaim skipped: {}", e.getMessage());
        }
    }

    /** 后台消费主循环：长轮询阻塞拉取 Stream 消息，直到应用关闭（阻塞等待期间不占 CPU）。 */
    private void pollLoop() {
        RStream<String, String> stream = getStream();
        // 服务未关闭就持续消费；关闭时 stop() 置 false 并中断线程，循环随之退出
        while (running.get()) {
            try {
                // 以消费者组身份读取从未投递过的新消息：最多 10 条；没消息时阻塞等待最多 2 秒，有新消息立即返回
                Map<StreamMessageId, Map<String, String>> batch = readGroupSafely(stream);
                // 等满 2 秒仍无消息（或触发客户端阻塞保护重连）：回到循环开头继续等，同时检查 running 标志
                if (batch == null || batch.isEmpty()) {
                    continue;
                }
                // 逐条处理本批消息（处理方法内部是异步投递，不会长时间占用本线程）
                for (Map.Entry<StreamMessageId, Map<String, String>> entry : batch.entrySet()) {
                    dispatchMessage(stream, entry.getKey(), entry.getValue());
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                if (!running.get()) {
                    break;
                }
            } catch (Exception e) {
                // 应用正在关闭导致的中断属于正常退出，不报错
                if (!running.get() || Thread.currentThread().isInterrupted()) {
                    break;
                }
                Throwable cause = (e instanceof ExecutionException && e.getCause() != null) ? e.getCause() : e;
                String msg = cause.getMessage() == null ? "" : cause.getMessage();
                if (msg.contains("NOGROUP")) {
                    // Redis 重启清库后消费者组丢失，重新创建即可恢复消费
                    ensureConsumerGroup();
                } else {
                    log.warn("InquestSavedEventConsumer poll error (will retry in 2s): {}", msg);
                }
                // 出错后稍等再重试，避免 Redis 故障时空转刷日志
                sleepAfterPollError();
            }
        }
    }

    /**
     * 安全执行 {@code XREADGROUP} 阻塞拉取，规避 Redisson 3.52.0 上游类型转换缺陷。
     *
     * <p>原因：{@code XREADGROUP_BLOCKING_SINGLE} 使用 {@code ListMultiDecoder2} 解码返回 {@code Map}，
     * 但当客户端阻塞保护定时器（{@code BLOCK + 3s}）先于服务端回包触发（如网络抖动、Redis 短暂卡顿或进程被暂停）时，
     * Redisson {@code RedisExecutor} 会误将 {@code Collections.emptyList()} 写入结果 Future，
     * 直接调用同步 {@code stream.readGroup(...)} 会抛出 {@code EmptyList cannot be cast to Map}；
     * 改用异步 API 取原始对象并做类型判断即可安全退化为空 Map（同时 Redisson 内部已完成连接快重连）。
     */
    @SuppressWarnings("unchecked")
    Map<StreamMessageId, Map<String, String>> readGroupSafely(RStream<String, String> stream)
            throws ExecutionException, InterruptedException {
        RFuture<?> future = stream.readGroupAsync(
                LexGuardConstants.REDIS_STREAM_INQUEST_GROUP,
                consumerName,
                StreamReadGroupArgs.neverDelivered()
                        .count(10)
                        .timeout(Duration.ofSeconds(2))
        );
        try {
            Object raw = future.toCompletableFuture().get();
            if (raw instanceof Map<?, ?> map) {
                return (Map<StreamMessageId, Map<String, String>>) map;
            }
            // 命中 Redisson 阻塞保护超时返回空 List 或 null 时，按本轮无消息处理
            log.debug("RStream readGroupAsync returned non-Map fallback ({}), treating as empty batch",
                    raw == null ? "null" : raw.getClass().getName());
            return Map.of();
        } catch (InterruptedException ie) {
            future.cancel(false);
            throw ie;
        }
    }

    /** 处理单条事件：反序列化为 {@link InquestSavedEvent} 后交给 {@link FourLayerOrchestrator} 异步分析，分析完成/合入防抖槽后再确认 ACK。 */
    private void dispatchMessage(RStream<String, String> stream,
                                 StreamMessageId msgId,
                                 Map<String, String> fields) {
        // 取出生产端写入的 JSON 载荷；空消息直接确认丢弃
        String payload = fields == null ? null : fields.get("payload");
        if (payload == null || payload.isBlank()) {
            ackQuietly(stream, msgId);
            return;
        }
        // 1. 仅把 JSON 反序列化失败视为毒丸消息并 ACK 丢弃，防止格式错误卡死后续正常事件
        InquestSavedEvent event;
        try {
            event = objectMapper.readValue(payload, InquestSavedEvent.class);
        } catch (JsonProcessingException e) {
            log.error("[CONSUMER:InquestSaved] malformed payload msgId={}, acking to avoid poison loop: {}",
                    msgId, e.getMessage());
            ackQuietly(stream, msgId);
            return;
        }
        // 2. 反序列化成功后交给编排器异步分析；若同步投递意外抛错则不 ACK，保留在 Pending 队列等待重认领
        try {
            log.info("[CONSUMER:InquestSaved] received eventId={} msgId={} inquestId={} docId={} trigger={} delta={}",
                    event.getEventId(), msgId, event.getInquestId(), event.getDocumentId(),
                    event.getTriggerType(), event.getDeltaChars());
            // 第二个参数是回调：分析完成（或已合入防抖槽）后才确认 ACK，宕机或配额满拒绝则消息留在 Pending 等待重认领
            orchestrator.handleInquestSavedEvent(event, () -> ackQuietly(stream, msgId));
        } catch (Exception e) {
            log.warn("[CONSUMER:InquestSaved] dispatch error msgId={} eventId={}, leaving unacked for PEL retry: {}",
                    msgId, event.getEventId(), e.getMessage());
        }
    }

    private void ensureConsumerGroup() {
        try {
            getStream().createGroup(StreamCreateGroupArgs
                    .name(LexGuardConstants.REDIS_STREAM_INQUEST_GROUP)
                    .id(StreamMessageId.NEWEST)
                    .makeStream());
            log.info("Created Redis Stream consumer group {} on {}",
                    LexGuardConstants.REDIS_STREAM_INQUEST_GROUP,
                    LexGuardConstants.REDIS_STREAM_INQUEST_SAVED);
        } catch (Exception e) {
            if (e.getMessage() == null || !e.getMessage().contains("BUSYGROUP")) {
                log.warn("Consumer group init notice for {}: {}",
                        LexGuardConstants.REDIS_STREAM_INQUEST_SAVED, e.getMessage());
            }
        }
    }

    private RStream<String, String> getStream() {
        return redissonClient.getStream(LexGuardConstants.REDIS_STREAM_INQUEST_SAVED, StringCodec.INSTANCE);
    }

    private void ackQuietly(RStream<String, String> stream, StreamMessageId msgId) {
        try {
            stream.ack(LexGuardConstants.REDIS_STREAM_INQUEST_GROUP, msgId);
        } catch (Exception e) {
            log.debug("Failed to ack stream msgId={}: {}", msgId, e.getMessage());
        }
    }

    private void sleepAfterPollError() {
        try {
            Thread.sleep(POLL_ERROR_BACKOFF_MS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }
}
