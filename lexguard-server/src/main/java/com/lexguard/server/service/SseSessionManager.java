package com.lexguard.server.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 带事件回放缓冲（Replay Buffer）的 SSE 会话管理器：
 * 彻底消除 POST /trigger 返回 clientId 到前端建立 GET /sse/{clientId} 之间的竞态窗口，
 * 确保 <10ms 产出的 NOTE_PARSED / QC_TYPO_RULE 绝不丢失，并支持 Last-Event-ID 断线重连补发。
 */
@Slf4j
@Component
public class SseSessionManager {

    private static final long SESSION_TTL_MS = 5 * 60 * 1000L;
    private final Map<String, SessionHolder> sessions = new ConcurrentHashMap<>();

    private record BufferedEvent(long id, String eventName, Object data) {
    }

    private static class SessionHolder {
        final AtomicLong seq = new AtomicLong(0);
        final List<BufferedEvent> buffer = new ArrayList<>();
        volatile SseEmitter emitter;
        volatile boolean completed;
        volatile long lastTouchMs = Instant.now().toEpochMilli();
    }

    public void createSession(String clientId) {
        sessions.put(clientId, new SessionHolder());
    }

    public SseEmitter attach(String clientId, String lastEventIdHeader) {
        SessionHolder holder = sessions.computeIfAbsent(clientId, k -> new SessionHolder());
        SseEmitter emitter = new SseEmitter(240_000L);

        long lastSeenId = 0L;
        if (lastEventIdHeader != null && !lastEventIdHeader.isBlank()) {
            try {
                lastSeenId = Long.parseLong(lastEventIdHeader.trim());
            } catch (NumberFormatException ignored) {
            }
        }

        emitter.onCompletion(() -> {
            synchronized (holder) {
                if (holder.emitter == emitter) {
                    holder.emitter = null;
                }
            }
        });
        emitter.onTimeout(() -> {
            synchronized (holder) {
                if (holder.emitter == emitter) {
                    holder.emitter = null;
                }
            }
        });

        synchronized (holder) {
            holder.emitter = emitter;
            holder.lastTouchMs = Instant.now().toEpochMilli();
            for (BufferedEvent ev : holder.buffer) {
                if (ev.id() > lastSeenId) {
                    sendInternal(holder, emitter, ev);
                }
            }
            if (holder.completed) {
                try {
                    emitter.complete();
                } catch (Exception ignored) {
                }
            }
        }
        return emitter;
    }

    public void emit(String clientId, String eventName, Object data) {
        if (clientId == null || clientId.isBlank()) {
            return;
        }
        SessionHolder holder = sessions.computeIfAbsent(clientId, k -> new SessionHolder());
        synchronized (holder) {
            holder.lastTouchMs = Instant.now().toEpochMilli();
            BufferedEvent ev = new BufferedEvent(holder.seq.incrementAndGet(), eventName, data);
            holder.buffer.add(ev);
            if (holder.emitter != null) {
                sendInternal(holder, holder.emitter, ev);
            }
        }
    }

    public void complete(String clientId) {
        SessionHolder holder = sessions.get(clientId);
        if (holder == null) {
            return;
        }
        synchronized (holder) {
            holder.completed = true;
            holder.lastTouchMs = Instant.now().toEpochMilli();
            if (holder.emitter != null) {
                try {
                    holder.emitter.complete();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private void sendInternal(SessionHolder holder, SseEmitter emitter, BufferedEvent ev) {
        try {
            emitter.send(SseEmitter.event()
                    .id(String.valueOf(ev.id()))
                    .name(ev.eventName())
                    .data(ev.data()));
        } catch (Exception e) {
            log.debug("SSE send failed for event {}: {}", ev.eventName(), e.getMessage());
            holder.emitter = null;
        }
    }

    @Scheduled(fixedDelay = 60_000L)
    public void evictExpiredSessions() {
        long now = Instant.now().toEpochMilli();
        sessions.entrySet().removeIf(e -> now - e.getValue().lastTouchMs > SESSION_TTL_MS);
    }
}
