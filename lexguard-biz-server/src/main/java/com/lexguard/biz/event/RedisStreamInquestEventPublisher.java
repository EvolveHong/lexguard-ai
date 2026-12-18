package com.lexguard.biz.event;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lexguard.common.event.InquestSavedEvent;
import com.lexguard.common.model.LexGuardConstants;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RStream;
import org.redisson.api.RedissonClient;
import org.redisson.api.StreamMessageId;
import org.redisson.api.stream.StreamAddArgs;
import org.redisson.client.codec.StringCodec;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * 基于 Redisson {@code RStream}（Redis Streams）的轻量持久事件发布器实现。
 *
 * <p>为什么用 Redis Streams 而不是 Redis Pub/Sub（{@code RTopic}）：
 * <ul>
 *   <li>{@code RTopic} 是发完即忘的全量广播，多台 {@code ai-server} 实例会重复消费同一笔录浪费 GPU 且重启丢消息；</li>
 *   <li>{@code RStream} 支持 Consumer Group 竞争消费、AOF/RDB 持久化、手动 {@code XACK} 与 Pending 超时重认领，
 *       同时复用现有 Redis 零新增运维组件，并采用 {@code MAXLEN ~ 5000} 近似裁剪控制内存上限。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "lexguard.event.broker", havingValue = "redis-stream", matchIfMissing = true)
public class RedisStreamInquestEventPublisher implements InquestEventPublisher {

    /** 事件流近似保留条数上限（{@code MAXLEN ~ 5000}，防止历史事件无限堆积占满 Redis 内存） */
    private static final int STREAM_MAX_LEN = 5000;

    private final RedissonClient redissonClient;
    private final ObjectMapper objectMapper;

    /**
     * 将「笔录已保存」事件序列化为 JSON 并追加到 Redis Stream {@code lg:stream:inquest:saved}，供 {@code lexguard-ai-server} 的
     * {@code InquestSavedEventConsumer} 消费并触发 AI 分析；由 {@code InquestBizService#saveInquestNote} 在 MySQL 事务提交、ES 投影完成后调用。
     */
    @Override
    public boolean publishInquestSaved(InquestSavedEvent event) {
        if (event == null) {
            return false;
        }
        try {
            // 事件对象 → JSON 字符串，作为消息载荷
            String json = objectMapper.writeValueAsString(event);
            RStream<String, String> stream = redissonClient.getStream(
                    LexGuardConstants.REDIS_STREAM_INQUEST_SAVED, StringCodec.INSTANCE);
            // 追加一条消息，并大致保留最近 5000 条（近似裁剪，防止历史消息占满 Redis 内存）
            StreamMessageId msgId = stream.add(StreamAddArgs.entry("payload", json)
                    .trimNonStrict()
                    .maxLen(STREAM_MAX_LEN)
                    .noLimit());
            log.info("[EVENT:InquestSaved] published eventId={} msgId={} inquestId={} docId={} trigger={} delta={}",
                    event.getEventId(), msgId, event.getInquestId(), event.getDocumentId(),
                    event.getTriggerType(), event.getDeltaChars());
            return true;
        } catch (Exception e) {
            // 故障隔离：事件通道异常绝不阻断核心保存主流程，仅记录告警供运维排查
            log.warn("[EVENT:InquestSaved] failed to publish eventId={} inquestId={}: {}",
                    event.getEventId(), event.getInquestId(), e.getMessage());
            return false;
        }
    }
}
