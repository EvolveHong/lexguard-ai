package com.lexguard.ai.infrastructure.security;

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
 * AI 服务 HTTP 请求 JWT 身份解析与上下文绑定过滤器。
 * <p>
 * 执行顺序设为 {@code HIGHEST_PRECEDENCE + 10}（紧跟 {@code aiCorsFilter} 之后），保证跨域预检已先放行。
 * 职责：
 * <ol>
 *     <li>从请求头 {@code Authorization: Bearer <token>} 或 {@code GET} 查询参数 {@code ?token=} 提取 JWT；</li>
 *     <li>有令牌则严格验签，非法或过期立即短路返回 HTTP 401 JSON；</li>
 *     <li>无令牌时自动回退至本地演示默认民警并现场签发合法 JWT，确保开发环境免登录调试时下游 MCP/ABAC 链路仍有一致身份；</li>
 *     <li>在 {@code finally} 块强制清理 {@link PoliceContextHolder}（ThreadLocal），杜绝 Servlet 线程复用导致警员身份串号。</li>
 * </ol>
 */
@Slf4j
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
@RequiredArgsConstructor
public class AiJwtAuthFilter extends OncePerRequestFilter {

    private final JwtTokenProvider jwtTokenProvider;

    /** 无 Token 时的默认演示办案民警身份（城东派出所 P10086，仅用于本地免登演示与探活兜底） */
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
                // 未携带令牌时为默认演示警员现场签发有效 JWT，使后续 MCP 跨服务透传链路保持完整
                String fallbackJwt = jwtTokenProvider.createToken(DEFAULT_DEV_POLICE);
                PoliceContextHolder.set(DEFAULT_DEV_POLICE, fallbackJwt);
            }
            filterChain.doFilter(request, response);
        } finally {
            // 必须清理 ThreadLocal，防止 Tomcat 工作线程复用引发跨请求身份串号
            PoliceContextHolder.clear();
        }
    }

    /**
     * 提取请求中的 JWT：
     * <ul>
     *     <li>优先从标准 {@code Authorization: Bearer <jwt>} 请求头获取；</li>
     *     <li>仅对 {@code GET} 请求额外兼容 {@code ?token=} 查询参数，以适配浏览器原生 {@code EventSource}
     *         订阅 SSE（{@code /api/analyze/sse/{clientId}}）时无法设置自定义请求头的限制。</li>
     * </ul>
     */
    private String extractToken(HttpServletRequest request) {
        String auth = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (auth != null && auth.startsWith("Bearer ")) {
            return auth.substring(7).trim();
        }
        if ("GET".equalsIgnoreCase(request.getMethod())) {
            String queryToken = request.getParameter("token");
            return queryToken == null ? null : queryToken.trim();
        }
        return null;
    }
}
