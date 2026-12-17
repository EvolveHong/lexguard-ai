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
 * 有状态 SSE 会话管理器（支持早期事件缓冲、{@code Last-Event-ID} 断线重连断点续传与定时内存保活回收）。
 *
 * <p>核心解决异步流式分析的两大真实生产痛点：
 * <ol>
 *   <li><b>触发与建连时间差不丢事件</b>：{@code triggerAsync} 返回 {@code clientId} 后，后台线程可能已发出 {@code NOTE_PARSED}/{@code QC_TYPO_RULE}
 *       而前端尚未连上 SSE；本类为每个会话维护带单调递增 ID 的内存事件缓冲区 {@code buffer}，待客户端连入立即按序补发。</li>
 *   <li><b>网络抖动断线重连断点续传</b>：每条事件附带递增 {@code id}；浏览器 EventSource 断线重连携带 {@code Last-Event-ID} 请求头时，
 *       仅补发 {@code id > lastSeenId} 的未收事件，既不丢消息也不重复渲染；若期间流水线已结束则补发完立即关闭连接。</li>
 *   <li><b>防旧连接回调误杀与内存泄露保护</b>：回调清理通过对象引用比对防止旧连接超时误清已重连的新连接；
 *       后台每 60s 自动淘汰超过 5 分钟未活跃的会话。</li>
 * </ol>
 */
@Slf4j
@Component
public class SseSessionManager {

    /** 会话内存缓冲保留时长（5 分钟无活动即回收，兼顾断线重连窗口与防内存泄露） */
    private static final long SESSION_TTL_MS = 5 * 60 * 1000L;
    private final Map<String, SessionHolder> sessions = new ConcurrentHashMap<>();

    /** 单条带递增序号的缓冲事件（用于实时推送及重连回放） */
    private record BufferedEvent(long id, String eventName, Object data) {
    }

    /** 单个 {@code clientId} 对应的会话状态容器（所有读写在 {@code synchronized(holder)} 下串行保证事件严格有序） */
    private static class SessionHolder {
        /** 单调递增事件序号，对应 SSE 协议中的 {@code id:} 字段 */
        final AtomicLong seq = new AtomicLong(0);
        /** 全量有序事件缓冲，供延迟建连与断线重连按 {@code Last-Event-ID} 回放 */
        final List<BufferedEvent> buffer = new ArrayList<>();
        /** 当前绑定的活跃长连接（未连接或已断线时为 {@code null}） */
        volatile SseEmitter emitter;
        /** 后台分析流水线是否已结束（用于重连补发完毕后立即收口） */
        volatile boolean completed;
        /** 最近活跃时间戳（用于定时过期淘汰） */
        volatile long lastTouchMs = Instant.now().toEpochMilli();
    }

    /**
     * 预创建 SSE 会话缓冲（在异步任务入队前调用，确保任何早期事件都能被可靠接住）。
     */
    public void createSession(String clientId) {
        sessions.put(clientId, new SessionHolder());
    }

    /**
     * 前端建立或断线重连 SSE 流，绑定新 {@link SseEmitter} 并按 {@code Last-Event-ID} 补发所有漏收事件。
     *
     * @param clientId          分析会话 ID
     * @param lastEventIdHeader 浏览器自动携带的 {@code Last-Event-ID} 请求头（首次建连为空，视为 0）
     * @return 超时时间为 240 秒（4 分钟，覆盖完整 L0~L3 深度推理周期）的 {@link SseEmitter}
     */
    public SseEmitter attach(String clientId, String lastEventIdHeader) {
        SessionHolder holder = sessions.computeIfAbsent(clientId, k -> new SessionHolder());
        // 单连接超时 240s，避免 L2/L3 深度推理尚未结束就被服务端提前断开
        SseEmitter emitter = new SseEmitter(240_000L);

        long lastSeenId = 0L;
        if (lastEventIdHeader != null && !lastEventIdHeader.isBlank()) {
            try {
                lastSeenId = Long.parseLong(lastEventIdHeader.trim());
            } catch (NumberFormatException ignored) {
            }
        }

        // 仅当当前挂载的仍是本 emitter 引用时才置空，防止旧连接迟到的完成/超时回调误杀已重连的新连接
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

        // 在同一把 holder 锁内完成「绑定新连接 + 补发漏收事件 + 完结态收口」，彻底杜绝补发期间并发 emit 导致的乱序或漏发
        synchronized (holder) {
            holder.emitter = emitter;
            holder.lastTouchMs = Instant.now().toEpochMilli();
            for (BufferedEvent ev : holder.buffer) {
                if (ev.id() > lastSeenId) {
                    sendInternal(holder, emitter, ev);
                }
            }
            // 若后台流水线在客户端建连/重连前就已跑完，补发完全部事件后立即正常结束流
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
     * 向指定会话写入并推送一条具名 SSE 事件（如 {@code NOTE_PARSED}、{@code QC_DONE}、{@code TRACE_LOG}、{@code FINAL_SUCCESS}）。
     *
     * <p>无论客户端当前是否在线，事件都会先分配递增 ID 并写入内存缓冲；在线时立即下发，离线时静默暂存待重连补发。
     */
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

    /**
     * 标记会话对应的分析流水线已终结并关闭当前活跃 SSE 连接；
     * 内存缓冲仍会保留至 TTL（5 分钟）过期，允许断线中的客户端重连拉取最后几条终态消息。
     */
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

    /**
     * 底层发送封装：推送失败（如对端主动断开或网络中断）时静默摘除失效 emitter，
     * 保留缓冲事件静待客户端携 {@code Last-Event-ID} 自动重连续传。
     */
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

    /**
     * 每 60 秒后台清理超过 5 分钟（{@link #SESSION_TTL_MS}）无读写活动的陈旧会话，防止内存累积泄露。
     */
    @Scheduled(fixedDelay = 60_000L)
    public void evictExpiredSessions() {
        long now = Instant.now().toEpochMilli();
        sessions.entrySet().removeIf(e -> now - e.getValue().lastTouchMs > SESSION_TTL_MS);
    }
}
