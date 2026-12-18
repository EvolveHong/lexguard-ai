package com.lexguard.ai.event;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.redisson.api.RFuture;
import org.redisson.api.RStream;
import org.redisson.api.StreamMessageId;
import org.redisson.api.stream.StreamReadGroupArgs;

import java.util.Collections;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 守护 {@link InquestSavedEventConsumer#readGroupSafely} 对 Redisson 阻塞保护超时返回 {@code Collections.emptyList()} 的容错能力。
 */
class InquestSavedEventConsumerTest {

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void readGroupSafelyShouldHandleRedissonEmptyListFallbackWithoutClassCastException() throws Exception {
        RStream<String, String> stream = mock(RStream.class);
        RFuture rawFuture = mock(RFuture.class);
        // 复现 Redisson 3.52.0 RedisExecutor.handleBlockingOperations 超时写入 Collections.emptyList() 的行为
        when(rawFuture.toCompletableFuture()).thenReturn(CompletableFuture.completedFuture(Collections.emptyList()));
        when(stream.readGroupAsync(anyString(), anyString(), any(StreamReadGroupArgs.class))).thenReturn(rawFuture);

        InquestSavedEventConsumer consumer = new InquestSavedEventConsumer(null, new ObjectMapper(), null);
        Map<StreamMessageId, Map<String, String>> batch = consumer.readGroupSafely(stream);
        assertThat(batch).isNotNull().isEmpty();

        // 正常返回消息 Map 时应原样透传
        StreamMessageId id = new StreamMessageId(1700000000000L, 0);
        Map<StreamMessageId, Map<String, String>> realBatch = Map.of(id, Map.of("payload", "{\"inquestId\":\"INQ_9001\"}"));
        when(rawFuture.toCompletableFuture()).thenReturn(CompletableFuture.completedFuture(realBatch));
        Map<StreamMessageId, Map<String, String>> out = consumer.readGroupSafely(stream);
        assertThat(out).containsKey(id);
    }
}
