package com.lexguard.ai.service;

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
 * 有状态 SSE 会话与常驻笔录频道管理器（支持早期事件缓冲、{@code Last-Event-ID} 断点续传、常驻多轮推送与心跳保活）。
 *
 * <p>同时兼容两类订阅模式：
 * <ol>
 *   <li><b>常驻笔录事件频道（{@code INQ:{inquestId}}，推荐默认）</b>：民警打开笔录工作台即建立长连接，
 *       后续每次在 {@code biz-server} 保存笔录经消息流触发 {@code ai-server} 分析时，通过 {@code ANALYSIS_STARTED} 界定新轮次，
 *       单轮 {@code FINAL_SUCCESS} 后不关闭连接；内置 25s SSE 注释心跳与 200 条环形事件上限防内存泄露；</li>
 *   <li><b>一次性触发会话（{@code SSE_xxx}，向后兼容）</b>：供传统 {@code trigger → sse/{clientId}} 流程使用，单轮结束后关闭流。</li>
 * </ol>
 */
@Slf4j
@Component
public class SseSessionManager {

    /** 非活跃会话内存缓冲保留时长（5 分钟无活动且无活跃连接即回收） */
    private static final long SESSION_TTL_MS = 5 * 60 * 1000L;
    /** 单个频道最多保留的历史缓冲事件条数（防止长连接工作台无限堆积内存） */
    private static final int MAX_BUFFER_SIZE = 200;
    /** 常驻笔录频道超时时长（30 分钟，到期后浏览器 EventSource 携 Last-Event-ID 无缝重连） */
    private static final long PERSISTENT_TIMEOUT_MS = 30 * 60 * 1000L;
    /** 一次性触发会话超时时长（4 分钟，覆盖完整 L0~L3 深度推理周期） */
    private static final long ONESHOT_TIMEOUT_MS = 240_000L;

    private final Map<String, SessionHolder> sessions = new ConcurrentHashMap<>();

    /** 单条带递增序号的缓冲事件（用于实时推送及断线重连回放） */
    private record BufferedEvent(long id, String eventName, Object data) {
    }

    /** 单个频道/会话状态容器（所有读写在专属 {@code lock} 监视器内串行保证事件严格有序） */
    private static class SessionHolder {
        final Object lock = new Object();
        final AtomicLong seq = new AtomicLong(0);
        final List<BufferedEvent> buffer = new ArrayList<>();
        volatile SseEmitter emitter;
        /** 是否为常驻笔录频道（单轮结束不关闭 emitter） */
        volatile boolean persistent;
        /** 当前是否正有一轮分析流水线在运行（用于新打开页面时决定是否回放本轮早期事件） */
        volatile boolean runActive;
        /** 最近一轮分析的起始事件序号 */
        volatile long latestRunStartSeq = 1L;
        /** 一次性会话是否已终结 */
        volatile boolean completed;
        volatile long lastTouchMs = Instant.now().toEpochMilli();
    }

    /**
     * 构造某场审讯笔录的常驻 SSE 频道键（例如 {@code INQ:INQ_9001}）。
     */
    public static String inquestChannelKey(String inquestId) {
        return "INQ:" + (inquestId == null ? "" : inquestId.trim());
    }

    /**
     * 判断给定会话/频道键是否属于常驻笔录频道。
     */
    public static boolean isPersistentChannel(String key) {
        return key != null && key.startsWith("INQ:");
    }

    /**
     * 预创建一次性 SSE 会话缓冲（在异步任务入队前调用，接住早期事件）。
     */
    public void createSession(String clientId) {
        sessions.put(clientId, new SessionHolder());
    }

    /**
     * 标记常驻频道开启新一轮分析流水线，记录本轮起始事件序号。
     */
    public void markRunStart(String channelKey) {
        if (channelKey == null || channelKey.isBlank()) {
            return;
        }
        SessionHolder holder = sessions.computeIfAbsent(channelKey, k -> new SessionHolder());
        synchronized (holder.lock) {
            holder.persistent = isPersistentChannel(channelKey);
            holder.runActive = true;
            holder.completed = false;
            holder.latestRunStartSeq = holder.seq.get() + 1;
            holder.lastTouchMs = Instant.now().toEpochMilli();
        }
    }

    /**
     * 标记常驻频道当前轮次分析结束（仅复位运行标记，不关闭长连接以便接收后续保存事件）。
     */
    public void markRunFinished(String channelKey) {
        SessionHolder holder = sessions.get(channelKey);
        if (holder == null) {
            return;
        }
        synchronized (holder.lock) {
            holder.runActive = false;
            holder.lastTouchMs = Instant.now().toEpochMilli();
        }
    }

    /**
     * 绑定常驻笔录 SSE 频道：
     * <ul>
     *   <li>若携带 {@code Last-Event-ID}（网络闪断重连）：严格补发 {@code id > lastSeenId} 的全部漏收事件；</li>
     *   <li>若首次建连（无 {@code Last-Event-ID}）：仅当当前正有分析在跑时回放本轮早期事件，空闲时推送 {@code CHANNEL_READY} 等待保存事件。</li>
     * </ul>
     */
    public SseEmitter attachPersistent(String channelKey, String lastEventIdHeader) {
        SessionHolder holder = sessions.computeIfAbsent(channelKey, k -> new SessionHolder());
        SseEmitter emitter = new SseEmitter(PERSISTENT_TIMEOUT_MS);
        long lastSeenId = parseLastEventId(lastEventIdHeader);
        boolean hasLastEventId = lastEventIdHeader != null && !lastEventIdHeader.isBlank();

        bindCleanupCallbacks(holder, emitter);

        SseEmitter previousEmitter;
        synchronized (holder.lock) {
            previousEmitter = holder.emitter;
            holder.persistent = true;
            holder.emitter = emitter;
            holder.lastTouchMs = Instant.now().toEpochMilli();
            if (hasLastEventId) {
                for (BufferedEvent ev : holder.buffer) {
                    if (ev.id() > lastSeenId) {
                        sendInternal(holder, emitter, ev);
                    }
                }
            } else if (holder.runActive) {
                // 打开页面瞬间恰有后台保存事件在跑，补发本轮从 ANALYSIS_STARTED 起的全部事件
                for (BufferedEvent ev : holder.buffer) {
                    if (ev.id() >= holder.latestRunStartSeq) {
                        sendInternal(holder, emitter, ev);
                    }
                }
            } else {
                sendQuietReady(holder, emitter, channelKey);
            }
        }
        // 新连接挂载完成后显式关闭被替换的旧连接，避免页面频繁刷新时旧连接残留占用 Servlet 异步句柄
        if (previousEmitter != null && previousEmitter != emitter) {
            try {
                previousEmitter.complete();
            } catch (Exception ignored) {
            }
        }
        return emitter;
    }

    /**
     * 前端建立或断线重连一次性 SSE 流（向后兼容 {@code /api/analyze/sse/{clientId}}）。
     */
    public SseEmitter attach(String clientId, String lastEventIdHeader) {
        if (isPersistentChannel(clientId)) {
            return attachPersistent(clientId, lastEventIdHeader);
        }
        SessionHolder holder = sessions.computeIfAbsent(clientId, k -> new SessionHolder());
        SseEmitter emitter = new SseEmitter(ONESHOT_TIMEOUT_MS);
        long lastSeenId = parseLastEventId(lastEventIdHeader);

        bindCleanupCallbacks(holder, emitter);

        synchronized (holder.lock) {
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

    /**
     * 向指定会话或常驻笔录频道写入并推送具名 SSE 事件（自动按 200 条上限滚动裁剪缓冲）。
     */
    public void emit(String clientId, String eventName, Object data) {
        if (clientId == null || clientId.isBlank()) {
            return;
        }
        SessionHolder holder = sessions.computeIfAbsent(clientId, k -> new SessionHolder());
        synchronized (holder.lock) {
            if (isPersistentChannel(clientId)) {
                holder.persistent = true;
            }
            holder.lastTouchMs = Instant.now().toEpochMilli();
            BufferedEvent ev = new BufferedEvent(holder.seq.incrementAndGet(), eventName, data);
            holder.buffer.add(ev);
            if (holder.buffer.size() > MAX_BUFFER_SIZE) {
                holder.buffer.removeFirst();
            }
            if (holder.emitter != null) {
                sendInternal(holder, holder.emitter, ev);
            }
        }
    }

    /**
     * 结束一次性会话并关闭连接（若为常驻笔录频道则自动转为 {@link #markRunFinished} 保持通道不断开）。
     */
    public void complete(String clientId) {
        if (isPersistentChannel(clientId)) {
            markRunFinished(clientId);
            return;
        }
        SessionHolder holder = sessions.get(clientId);
        if (holder == null) {
            return;
        }
        synchronized (holder.lock) {
            holder.completed = true;
            holder.runActive = false;
            holder.lastTouchMs = Instant.now().toEpochMilli();
            if (holder.emitter != null) {
                try {
                    holder.emitter.complete();
                } catch (Exception ignored) {
                }
            }
        }
    }

    /**
     * 每 25 秒向所有在线常驻频道发送轻量 SSE 注释心跳，防止中间代理或浏览器在空闲等待保存期间切断连接。
     */
    @Scheduled(fixedDelay = 25_000L)
    public void sendPersistentHeartbeats() {
        for (SessionHolder holder : sessions.values()) {
            if (!holder.persistent || holder.emitter == null) {
                continue;
            }
            synchronized (holder.lock) {
                SseEmitter emitter = holder.emitter;
                if (emitter != null) {
                    try {
                        emitter.send(SseEmitter.event().comment("ping"));
                        holder.lastTouchMs = Instant.now().toEpochMilli();
                    } catch (Exception e) {
                        holder.emitter = null;
                    }
                }
            }
        }
    }

    /**
     * 每 60 秒后台清理超过 5 分钟无活动且已无在线连接的陈旧会话，防止内存累积泄露。
     */
    @Scheduled(fixedDelay = 60_000L)
    public void evictExpiredSessions() {
        long now = Instant.now().toEpochMilli();
        sessions.entrySet().removeIf(e -> {
            SessionHolder h = e.getValue();
            return h.emitter == null && !h.runActive && (now - h.lastTouchMs > SESSION_TTL_MS);
        });
    }

    private void bindCleanupCallbacks(SessionHolder holder, SseEmitter emitter) {
        // 仅当当前挂载的仍是本 emitter 引用时才置空，防止旧连接迟到回调误杀新重连
        Runnable clearIfCurrent = () -> {
            synchronized (holder.lock) {
                if (holder.emitter == emitter) {
                    holder.emitter = null;
                }
            }
        };
        emitter.onCompletion(clearIfCurrent);
        emitter.onTimeout(clearIfCurrent);
        emitter.onError(ex -> clearIfCurrent.run());
    }

    private long parseLastEventId(String header) {
        if (header == null || header.isBlank()) {
            return 0L;
        }
        try {
            return Long.parseLong(header.trim());
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    private void sendQuietReady(SessionHolder holder, SseEmitter emitter, String channelKey) {
        try {
            emitter.send(SseEmitter.event()
                    .name("CHANNEL_READY")
                    .data(Map.of("channel", channelKey, "status", "READY")));
        } catch (Exception e) {
            holder.emitter = null;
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
}
