package com.lexguard.ai.controller;

import com.lexguard.ai.infrastructure.entity.EvalSampleEntity;
import com.lexguard.ai.service.eval.OfflineEvalService;
import com.lexguard.common.api.ApiResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/eval")
@RequiredArgsConstructor
public class EvalController {

    private final OfflineEvalService offlineEvalService;

    @GetMapping("/samples")
    public ApiResponse<List<EvalSampleEntity>> listEvalSamples() {
        return ApiResponse.ok(offlineEvalService.listSamples());
    }

    @PostMapping("/run")
    public ApiResponse<Map<String, Object>> runEval() {
        return ApiResponse.ok(offlineEvalService.runEvalSuite());
    }
}
