package com.lexguard.ai.controller;

import com.lexguard.ai.qa.SmartQaService;
import com.lexguard.common.api.ApiResponse;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.Map;

/**
 * 【平面二：智能办案问答 Agent Harness】HTTP/SSE 接入层（{@code /api/qa}）。
 * <p>
 * 对接前端右侧智能问答侧边栏，提供流式交错块问答以及支持多实例集群广播的中止生成接口。
 */
@RestController
@RequestMapping("/api/qa")
@RequiredArgsConstructor
public class SmartQaController {

    private final SmartQaService smartQaService;

    /** 停止生成请求体：携带本次流在 {@code turn_start} 事件中下发的全局唯一 {@code streamId} */
    @Data
    public static class StopRequest {
        /** 待终止的问答流标识（格式如 {@code QA_xxxxxxxxxxxx}） */
        private String streamId;
    }

    /**
     * 流式智能问答入口（不经消息流，直连 SSE）：{@code POST /api/qa/stream} — 发起一轮流式智能办案问答。
     * <p>
     * 触发时机：民警在问答输入框提交提问时调用（前端通过 {@code fetch} 读取 SSE 流，以支持携带 {@code Authorization} JWT 头）；
     * 下游直接进入 {@link SmartQaService#streamAnswer} 启动单循环多跳 Agent 状态机并按需通过 MCP 网关调用 5 个只读工具。
     * <p>
     * 返回值：{@code text/event-stream} 实时事件流，按序推送
     * {@code turn_start / block_start / block_delta / block_stop / tool_use_start / tool_use_result / turn_done}。
     */
    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@RequestBody SmartQaService.QaStreamRequest req) {
        return smartQaService.streamAnswer(req);
    }

    /**
     * {@code POST /api/qa/stop} — 主动中断正在进行的问答流并立即释放 GPU 问答配额。
     * <p>
     * 触发时机：前端用户点击「停止生成」按钮时调用；支持单机直停与跨节点 Redisson {@code RTopic} 广播中止，
     * 返回 {@code streamId}、{@code localStopped} 与 {@code broadcasted} 状态。
     */
    @PostMapping("/stop")
    public ApiResponse<Map<String, Object>> stop(@RequestBody StopRequest req) {
        return ApiResponse.ok(smartQaService.stopStream(req.getStreamId()));
    }
}
