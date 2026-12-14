package com.lexguard.ai.controller;

import com.lexguard.ai.service.GpuQuotaDebounceService;
import com.lexguard.common.api.ApiResponse;
import com.lexguard.common.prompt.PromptTemplateProvider;
import com.lexguard.common.security.PoliceContextHolder;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
public class AiHealthController {

    private final GpuQuotaDebounceService quotaDebounceService;
    private final PromptTemplateProvider promptManager;

    @GetMapping("/health")
    public ApiResponse<Map<String, Object>> health() {
        return ApiResponse.ok(Map.of(
                "service", "lexguard-ai-server",
                "status", "UP"
        ));
    }

    @GetMapping("/system/status")
    public ApiResponse<Map<String, Object>> systemStatus() {
        return ApiResponse.ok(Map.of(
                "currentUser", PoliceContextHolder.getPrincipal() == null ? Map.of() : PoliceContextHolder.getPrincipal(),
                "quotas", quotaDebounceService.quotaSnapshot(),
                "promptVersions", promptManager.snapshotVersions()
        ));
    }
}
