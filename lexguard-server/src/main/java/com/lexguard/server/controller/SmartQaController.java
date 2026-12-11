package com.lexguard.server.controller;

import com.lexguard.common.api.ApiResponse;
import com.lexguard.server.qa.SmartQaService;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.Map;

@RestController
@RequestMapping("/api/qa")
@RequiredArgsConstructor
public class SmartQaController {

    private final SmartQaService smartQaService;

    @Data
    public static class StopRequest {
        private String streamId;
    }

    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@RequestBody SmartQaService.QaStreamRequest req) {
        return smartQaService.streamAnswer(req);
    }

    @PostMapping("/stop")
    public ApiResponse<Map<String, Object>> stop(@RequestBody StopRequest req) {
        return ApiResponse.ok(smartQaService.stopStream(req.getStreamId()));
    }
}
