package com.lexguard.server.security;

import com.lexguard.common.security.JwtTokenProvider;
import com.lexguard.common.security.PoliceContextHolder;
import com.lexguard.common.security.PolicePrincipal;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;

/**
 * 8081 主服务 JWT 解析过滤器：
 * - 解析 Authorization: Bearer <jwt>（或 SSE EventSource 的 ?token=... 参数）写入 PoliceContextHolder；
 * - 未传 Token 时，为了方便本地调试默认降级赋予城东主办民警身份（仅限 dev 演示，生产应严格 401）；
 * - finally 强制 clear()。
 */
@Slf4j
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
@RequiredArgsConstructor
public class ServerJwtAuthFilter extends OncePerRequestFilter {

    private final JwtTokenProvider jwtTokenProvider;

    private static final PolicePrincipal DEFAULT_DEV_POLICE = new PolicePrincipal(
            "P10086", "张警官（默认演示）", "ORG_CHENGDONG", "城东派出所", "3301/330102",
            List.of(PolicePrincipal.ROLE_HANDLER), null
    );

    @Override
    protected void doFilterInternal(@NonNull HttpServletRequest request,
                                    @NonNull HttpServletResponse response,
                                    @NonNull FilterChain filterChain) throws ServletException, IOException {
        try {
            String token = extractToken(request);
            if (token != null && !token.isBlank()) {
                try {
                    PolicePrincipal principal = jwtTokenProvider.parseToken(token);
                    PoliceContextHolder.set(principal, token);
                } catch (Exception e) {
                    log.warn("Invalid JWT on {}: {}", request.getRequestURI(), e.getMessage());
                    response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                    response.setContentType("application/json;charset=UTF-8");
                    response.getWriter().write("{\"code\":401,\"message\":\"无效的身份令牌\"}");
                    return;
                }
            } else {
                String fallbackJwt = jwtTokenProvider.createToken(DEFAULT_DEV_POLICE);
                PoliceContextHolder.set(DEFAULT_DEV_POLICE, fallbackJwt);
            }
            filterChain.doFilter(request, response);
        } finally {
            PoliceContextHolder.clear();
        }
    }

    private String extractToken(HttpServletRequest request) {
        String auth = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (auth != null && auth.startsWith("Bearer ")) {
            return auth.substring(7).trim();
        }
        // 仅在 GET/SSE 请求时读取 query 参数 token，避免在 POST multipart 之前触发请求体参数解析
        if ("GET".equalsIgnoreCase(request.getMethod())) {
            String queryToken = request.getParameter("token");
            return queryToken == null ? null : queryToken.trim();
        }
        return null;
    }
}
