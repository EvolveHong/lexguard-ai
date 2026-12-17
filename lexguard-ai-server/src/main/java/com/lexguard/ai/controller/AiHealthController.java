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

/**
 * AI 服务存活探针与运行态可观测性接入层（{@code /api}）。
 */
@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
public class AiHealthController {

    private final GpuQuotaDebounceService quotaDebounceService;
    private final PromptTemplateProvider promptManager;

    /**
     * {@code GET /api/health} — 轻量健康检查探针。
     * <p>
     * 触发时机：启动脚本探活、负载均衡或前端服务状态检测；返回服务名与 {@code UP} 状态。
     */
    @GetMapping("/health")
    public ApiResponse<Map<String, Object>> health() {
        return ApiResponse.ok(Map.of(
                "service", "lexguard-ai-server",
                "status", "UP"
        ));
    }

    /**
     * {@code GET /api/system/status} — AI 引擎运行态快照接口。
     * <p>
     * 触发时机：前端工作台初始化或监控面板刷新时调用；返回当前登录民警主体、
     * 三级 GPU 并发配额实时占用快照（global/manual/qa）以及已加载的 Prompt 模板版本清单。
     */
    @GetMapping("/system/status")
    public ApiResponse<Map<String, Object>> systemStatus() {
        return ApiResponse.ok(Map.of(
                "currentUser", PoliceContextHolder.getPrincipal() == null ? Map.of() : PoliceContextHolder.getPrincipal(),
                "quotas", quotaDebounceService.quotaSnapshot(),
                "promptVersions", promptManager.snapshotVersions()
        ));
    }
}
