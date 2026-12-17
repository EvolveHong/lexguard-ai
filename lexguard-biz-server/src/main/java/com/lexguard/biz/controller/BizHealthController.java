package com.lexguard.biz.controller;

import com.lexguard.common.api.ApiResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 业务中台健康探活控制器。
 *
 * <p>核心职责：提供轻量无状态的存活探针端点，供运维脚本、启动编排器或前端状态检查确认 {@code lexguard-biz-server} 已就绪。
 */
@RestController
@RequestMapping("/api/biz")
public class BizHealthController {

    /**
     * 服务存活检查接口。
     *
     * <p>调用方：运维/启动脚本或前端健康检查直连（无需认证）。
     */
    @GetMapping("/health")
    public ApiResponse<Map<String, Object>> health() {
        return ApiResponse.ok(Map.of(
                "service", "lexguard-biz-server",
                "status", "UP"
        ));
    }
}
