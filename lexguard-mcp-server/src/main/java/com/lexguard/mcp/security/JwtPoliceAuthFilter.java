package com.lexguard.mcp.security;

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

/**
 * MCP Server 跨服务 JWT 验签过滤器：
 * 1) 校验请求头中的 Authorization: Bearer <jwt>，非法/过期立即 401 拒绝；
 * 2) 解析出的权威 PolicePrincipal 与原始 JWT 写入 PoliceContextHolder，供 4 个薄 @Tool 验权并原样透传给 biz-server (8083) 执行统一 ABAC 过滤；
 * 3) 允许不带 Token 的协议探测请求（如 MCP initialize / tools/list），但任何涉密工具调用无主体验签必拒绝；
 * 4) finally 强制 clear() 杜绝 Tomcat 线程池复用导致的跨民警串号。
 */
@Slf4j
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
@RequiredArgsConstructor
public class JwtPoliceAuthFilter extends OncePerRequestFilter {

    private final JwtTokenProvider jwtTokenProvider;

    @Override
    protected void doFilterInternal(@NonNull HttpServletRequest request,
                                    @NonNull HttpServletResponse response,
                                    @NonNull FilterChain filterChain) throws ServletException, IOException {
        String authHeader = request.getHeader(HttpHeaders.AUTHORIZATION);
        try {
            if (authHeader != null && authHeader.startsWith("Bearer ")) {
                String token = authHeader.substring(7).trim();
                if (!token.isEmpty()) {
                    try {
                        PolicePrincipal principal = jwtTokenProvider.parseToken(token);
                        PoliceContextHolder.set(principal, token);
                    } catch (Exception e) {
                        log.warn("Invalid JWT on MCP request {}: {}", request.getRequestURI(), e.getMessage());
                        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                        response.setContentType("application/json;charset=UTF-8");
                        response.getWriter().write("{\"code\":401,\"message\":\"无效或已过期的民警身份令牌\"}");
                        return;
                    }
                }
            }
            filterChain.doFilter(request, response);
        } finally {
            PoliceContextHolder.clear();
        }
    }
}
