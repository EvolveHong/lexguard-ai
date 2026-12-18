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
 * MCP Server 跨服务 JWT 验签与安全上下文治理过滤器（高优先级 {@code HIGHEST_PRECEDENCE + 10}，确保先于 MCP 协议分发执行）。
 * <p>
 * 核心职责与安全不变式：
 * <ol>
 *   <li>校验请求头中的 {@code Authorization: Bearer <jwt>}：若携带令牌但签名非法或已过期，立即返回 HTTP 401 短路拒绝；</li>
 *   <li>将验签还原的权威 {@link PolicePrincipal} 与原始 JWT 写入 {@link PoliceContextHolder}，
 *       供 {@link com.lexguard.mcp.tool.PoliceMcpTools} 校验身份并原样透传给 {@code biz-server}（业务中台）执行统一 ABAC 过滤；</li>
 *   <li>允许不带 Token 的协议探测与健康检查请求放行（如 MCP {@code initialize} / {@code tools/list}、{@code /api/mcp/health}），
 *       但任何涉密业务工具执行时都会经 {@code requirePrincipal()} 强制检查，无主体必拒绝；</li>
 *   <li>在 {@code finally} 块中无条件调用 {@link PoliceContextHolder#clear()}，彻底杜绝 Tomcat 线程池复用引发的跨民警身份串号。</li>
 * </ol>
 */
@Slf4j
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
@RequiredArgsConstructor
public class JwtPoliceAuthFilter extends OncePerRequestFilter {

    /** 跨服务共享密钥的 HS256 JWT 验签器 */
    private final JwtTokenProvider jwtTokenProvider;

    @Override
    protected void doFilterInternal(@NonNull HttpServletRequest request,
                                    @NonNull HttpServletResponse response,
                                    @NonNull FilterChain filterChain) throws ServletException, IOException {
        // 1. 提取 HTTP Authorization 请求头（由 ai-server MCP 客户端从当前会话民警身份透传而来）
        String authHeader = request.getHeader(HttpHeaders.AUTHORIZATION);
        try {
            // 2. 仅对 Bearer 令牌执行密码学验签；未携带时保留空上下文以放行 MCP 握手与公开法条查询
            if (authHeader != null && authHeader.startsWith("Bearer ")) {
                String token = authHeader.substring(7).trim();
                if (!token.isEmpty()) {
                    try {
                        PolicePrincipal principal = jwtTokenProvider.parseToken(token);
                        // 同时缓存解析主体与原始 token：前者用于网关入口鉴权与审计日志，后者原样透传给 biz-server 做二次验签
                        PoliceContextHolder.set(principal, token);
                    } catch (Exception e) {
                        // 令牌被篡改、密钥不匹配或已过期：直接以统一 JSON 格式返回 401 阻断，不进入后续工具链路
                        log.warn("Invalid JWT on MCP request {}: {}", request.getRequestURI(), e.getMessage());
                        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                        response.setContentType("application/json;charset=UTF-8");
                        response.getWriter().write("{\"code\":401,\"message\":\"无效或已过期的民警身份令牌\"}");
                        return;
                    }
                }
            }
            // 3. 放行进入 MCP Streamable HTTP 端点或业务控制器
            filterChain.doFilter(request, response);
        } finally {
            // 4. 无论请求成功、抛异常还是提前 return，均强制清理当前工作线程的 ThreadLocal，防止线程复用串号泄密
            PoliceContextHolder.clear();
        }
    }
}
