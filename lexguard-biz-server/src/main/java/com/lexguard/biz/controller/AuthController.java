package com.lexguard.biz.controller;

import com.lexguard.common.api.ApiResponse;
import com.lexguard.common.security.JwtTokenProvider;
import com.lexguard.common.security.PolicePrincipal;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 民警模拟登录与 JWT 签发控制器（面向前端直连）。
 *
 * <p>核心职责：签发包含民警警号、所属办案单位、行政层级路径（{@code orgPath}）与角色（基层办案民警/市局法制审核员）
 * 的标准 JWT，支持在演示与联调中一键切换 3 个典型角色，直观验证跨所 ABAC 数据隔离与市局跨所审查权限。
 */
@RestController
@RequestMapping("/api/auth")
@RequiredArgsConstructor
public class AuthController {

    private final JwtTokenProvider jwtTokenProvider;

    /**
     * 模拟登录请求体。
     */
    @Data
    public static class MockLoginRequest {
        /** 预置民警角色标识：{@code P10086}（城东所，默认）、{@code P20001}（城西所）、{@code P90001}（市局法制审核员） */
        private String roleKey;
    }

    /**
     * 模拟民警登录并签发 24 小时有效 JWT。
     *
     * <p>调用方：前端登录/顶部角色切换栏直连（无需预先携带 JWT）。
     * 签发后的 JWT 将由前端随请求头发送至 biz-server / ai-server，并在 ai-server → mcp-server → biz-server 整条链路原样透传用于 ABAC 鉴权。
     */
    @PostMapping("/mock-login")
    public ApiResponse<Map<String, Object>> mockLogin(@RequestBody MockLoginRequest req) {
        String key = req == null || req.getRoleKey() == null ? "P10086" : req.getRoleKey();
        PolicePrincipal principal = switch (key) {
            case "P20001" -> new PolicePrincipal(
                    "P20001", "李警官（城西所）", "ORG_CHENGXI", "城西派出所", "3301/330103",
                    List.of(PolicePrincipal.ROLE_HANDLER), null
            );
            case "P90001" -> new PolicePrincipal(
                    "P90001", "王审核员（市局法制）", "ORG_CITY", "杭州市公安局法制支队", "3301",
                    List.of(PolicePrincipal.ROLE_CITY_AUDITOR), "3301/"
            );
            default -> new PolicePrincipal(
                    "P10086", "张警官（城东所）", "ORG_CHENGDONG", "城东派出所", "3301/330102",
                    List.of(PolicePrincipal.ROLE_HANDLER), null
            );
        };
        String token = jwtTokenProvider.createToken(principal);
        return ApiResponse.ok(Map.of("token", token, "principal", principal));
    }
}
