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
 * 业务中台统一 JWT 验签与民警上下文绑定过滤器。
 *
 * <p>核心职责与安全不变式：
 * <ul>
 *   <li><b>执行顺序</b>：{@code HIGHEST_PRECEDENCE + 10}，紧随 CORS 过滤器之后执行，覆盖前端直连与 8082 MCP 网关透传 JWT 的所有请求；</li>
 *   <li><b>柔性解析 + 业务强拦截</b>：仅当请求携带合法 {@code Authorization: Bearer <token>} 时，才将解析后的 {@link PolicePrincipal}
 *       及原始令牌写入线程局部上下文 {@link PoliceContextHolder}；未携带或验签失败不在此直接拦截（避免误伤登录/健康检查/内部非涉密接口），
 *       涉密接口在 Service 层严格校验 {@code principal != null} 否则抛出 {@link SecurityException}（映射 401）；</li>
 *   <li><b>防线程池串号</b>：必须在 {@code finally} 块中强制调用 {@link PoliceContextHolder#clear()}，
 *       彻底杜绝 Tomcat 工作线程复用导致上一个民警的 ABAC 权限上下文泄漏给下一个请求。</li>
 * </ul>
 */
@Slf4j
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
@RequiredArgsConstructor
public class BizJwtAuthFilter extends OncePerRequestFilter {

    private final JwtTokenProvider jwtTokenProvider;

    /**
     * 提取并校验 Bearer JWT，将其绑定到当前请求线程上下文，请求结束后无论成功与否一律清理。
     */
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
                        // 令牌过期或签名非法时不注入上下文，由下游涉密业务方法统一触发 401 拒绝
                        log.debug("Invalid JWT on biz-server {}: {}", request.getRequestURI(), e.getMessage());
                    }
                }
            }
            filterChain.doFilter(request, response);
        } finally {
            // 关键防串号保障：清理 ThreadLocal，防止线程池复用造成跨民警权限越权
            PoliceContextHolder.clear();
        }
    }
}
