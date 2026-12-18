package com.lexguard.common.security;

/**
 * 请求级民警安全上下文容器（基于 {@link ThreadLocal} 实现单请求线程隔离）。
 * <p>
 * 核心使用约束与安全不变式：
 * <ul>
 *   <li><b>成对写入与清理</b>：由各微服务 Servlet 鉴权过滤器（如 {@code mcp-server} {@code JwtPoliceAuthFilter}、{@code ai-server}/{@code biz-server} 鉴权过滤器）
 *       在请求入口调用 {@link #set(PolicePrincipal, String)} 写入，并<b>必须</b>在 {@code finally} 块中调用 {@link #clear()}，
 *       杜绝 Tomcat 线程池复用导致后一个请求误读上一位民警的身份（跨民警串号泄密）及内存泄漏；</li>
 *   <li><b>跨线程/异步流边界</b>：Reactor 异步流式场景或自定义工作线程池无法自动继承此 {@link ThreadLocal}，
 *       此类场景必须通过 {@code McpTransportContext} 或显式请求头传递原始 JWT，不可直接依赖本类。</li>
 * </ul>
 */
public final class PoliceContextHolder {

    /** 当前线程绑定的已验签民警身份主体 */
    private static final ThreadLocal<PolicePrincipal> PRINCIPAL_HOLDER = new ThreadLocal<>();
    /** 当前线程绑定的原始 JWT 字符串（便于薄网关 mcp-server 等原样透传给下游 biz-server 执行二次验签与 ABAC 过滤） */
    private static final ThreadLocal<String> RAW_JWT_HOLDER = new ThreadLocal<>();

    private PoliceContextHolder() {
    }

    /**
     * 绑定当前请求线程的民警身份主体与原始 JWT 令牌（仅限鉴权过滤器入口调用）。
     *
     * @param principal 经 {@link JwtTokenProvider#parseToken(String)} 验签解析的权威主体
     * @param rawJwt    原始 JWT 字符串（用于向下游跨服务透传）
     */
    public static void set(PolicePrincipal principal, String rawJwt) {
        PRINCIPAL_HOLDER.set(principal);
        RAW_JWT_HOLDER.set(rawJwt);
    }

    /**
     * 获取当前请求线程的民警身份主体；未携带令牌或未经过鉴权过滤器时返回 {@code null}。
     */
    public static PolicePrincipal getPrincipal() {
        return PRINCIPAL_HOLDER.get();
    }

    /**
     * 获取当前请求线程携带的原始 JWT 字符串；未携带令牌时返回 {@code null}。
     */
    public static String getRawJwt() {
        return RAW_JWT_HOLDER.get();
    }

    /**
     * 清除当前线程绑定的全部安全上下文。
     * <b>务必在请求结束的 {@code finally} 块中无条件调用</b>，防止线程池复用造成身份污染。
     */
    public static void clear() {
        PRINCIPAL_HOLDER.remove();
        RAW_JWT_HOLDER.remove();
    }
}
