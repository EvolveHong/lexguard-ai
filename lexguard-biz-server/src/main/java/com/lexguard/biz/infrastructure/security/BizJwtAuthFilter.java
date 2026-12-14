package com.lexguard.biz.infrastructure.security;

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
 * 业务中台统一 JWT 验签过滤器（解析透传的民警身份主体并注入 PoliceContextHolder，finally 强制清理防串号）。
 */
@Slf4j
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
@RequiredArgsConstructor
public class BizJwtAuthFilter extends OncePerRequestFilter {

    private final JwtTokenProvider jwtTokenProvider;

    @Override
    protected void doFilterInternal(@NonNull HttpServletRequest request,
                                    @NonNull HttpServletResponse response,
                                    @NonNull FilterChain filterChain) throws ServletException, IOException {
        try {
            String auth = request.getHeader(HttpHeaders.AUTHORIZATION);
            if (auth != null && auth.startsWith("Bearer ")) {
                String raw = auth.substring(7).trim();
                if (!raw.isEmpty()) {
                    try {
                        PolicePrincipal principal = jwtTokenProvider.parseToken(raw);
                        PoliceContextHolder.set(principal, raw);
                    } catch (Exception e) {
                        log.debug("Invalid JWT on biz-server {}: {}", request.getRequestURI(), e.getMessage());
                    }
                }
            }
            filterChain.doFilter(request, response);
        } finally {
            PoliceContextHolder.clear();
        }
    }
}
