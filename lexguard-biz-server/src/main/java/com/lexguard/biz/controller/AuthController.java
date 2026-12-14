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
 * 民警模拟登录与 JWT 签发接口（支持一键切换 3 个角色验证 ABAC 数据隔离）。
 */
@RestController
@RequestMapping("/api/auth")
@RequiredArgsConstructor
public class AuthController {

    private final JwtTokenProvider jwtTokenProvider;

    @Data
    public static class MockLoginRequest {
        private String roleKey;
    }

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
