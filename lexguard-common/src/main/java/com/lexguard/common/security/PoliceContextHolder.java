package com.lexguard.common.security;

/**
 * 请求级安全上下文（Servlet 入口写入，finally 必须 clear 防止线程复用串号）。
 * 注意：Reactor 异步流式场景不可直接依赖此 ThreadLocal，需通过 McpTransportContext 显式透传 JWT。
 */
public final class PoliceContextHolder {

    private static final ThreadLocal<PolicePrincipal> PRINCIPAL_HOLDER = new ThreadLocal<>();
    private static final ThreadLocal<String> RAW_JWT_HOLDER = new ThreadLocal<>();

    private PoliceContextHolder() {
    }

    public static void set(PolicePrincipal principal, String rawJwt) {
        PRINCIPAL_HOLDER.set(principal);
        RAW_JWT_HOLDER.set(rawJwt);
    }

    public static PolicePrincipal getPrincipal() {
        return PRINCIPAL_HOLDER.get();
    }

    public static String getRawJwt() {
        return RAW_JWT_HOLDER.get();
    }

    public static void clear() {
        PRINCIPAL_HOLDER.remove();
        RAW_JWT_HOLDER.remove();
    }
}
