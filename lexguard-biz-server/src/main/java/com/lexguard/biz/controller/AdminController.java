package com.lexguard.biz.controller;

import com.lexguard.biz.service.DemoResetService;
import com.lexguard.common.api.ApiResponse;
import com.lexguard.common.api.BizException;
import com.lexguard.common.security.PoliceContextHolder;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 演示环境运维接口（面向前端顶部「重置演示数据」按钮直连）。
 *
 * <p>防误触双保险：必须携带有效民警身份，且请求体显式带 {@code confirm=RESET}；
 * 另有配置开关 {@code lexguard.admin.reset-enabled} 可在非演示环境整体关闭。
 */
@RestController
@RequestMapping("/api/admin")
@RequiredArgsConstructor
public class AdminController {

    private final DemoResetService demoResetService;

    /** 一键恢复笔录与分析数据到初始种子状态（不影响法律知识库与词表） */
    @PostMapping("/reset-demo")
    public ApiResponse<Map<String, Object>> resetDemo(@RequestBody Map<String, String> body) {
        if (PoliceContextHolder.getPrincipal() == null) {
            throw new BizException(401, "未携带有效民警身份令牌，拒绝执行数据重置");
        }
        if (body == null || !"RESET".equals(body.get("confirm"))) {
            throw new BizException(400, "缺少确认标记 confirm=RESET，已拒绝执行");
        }
        return ApiResponse.ok(demoResetService.resetToSeed());
    }
}
