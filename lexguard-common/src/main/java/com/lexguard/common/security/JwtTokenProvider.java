package com.lexguard.common.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.List;

/**
 * 全平台统一 HS256 JWT 签发与验签工具。
 * <p>
 * 架构定位与跨服务一致性：
 * <ul>
 *   <li>{@code ai-server}（AI 编排服务登录鉴权签发）、{@code mcp-server}（MCP 网关工具入口验签）与 {@code biz-server}（业务中台数据权限收口验签）
 *       共享同一 HMAC 密钥与本解析逻辑，确保跨微服务透传的民警身份不可伪造；</li>
 *   <li>仅负责令牌的密码学签发、验签与主体还原，具体的角色判定与 ABAC 权限校验收敛在 {@link PolicePrincipal} 中执行。</li>
 * </ul>
 */
public class JwtTokenProvider {

    /** 本地开发与单元测试兜底密钥（满足 HS256 最低 256-bit / 32 字节密钥长度要求；生产环境须通过配置注入独立强密钥） */
    public static final String DEFAULT_DEV_SECRET = "LexGuard-AI-2026-Dev-Jwt-Secret-Key-At-Least-32-Bytes!!";

    /** HMAC-SHA256 对称签名密钥对象 */
    private final SecretKey secretKey;
    /** 令牌有效期（秒），默认 86400 秒（24 小时） */
    private final long ttlSeconds;

    /**
     * 初始化 JWT 签名器。
     *
     * @param secret     原始对称密钥字符串；若为空或不足 32 字节（不满足 HS256 规范），自动回退至 {@link #DEFAULT_DEV_SECRET} 防止启动失败
     * @param ttlSeconds 令牌签发有效期（秒）；非正数时默认使用 86400 秒（24 小时）
     */
    public JwtTokenProvider(String secret, long ttlSeconds) {
        // JJWT 的 hmacShaKeyFor 强制要求密钥不少于 256 bit（32 字节），过短时兜底开发密钥保障本地开箱即用
        String actual = (secret == null || secret.length() < 32) ? DEFAULT_DEV_SECRET : secret;
        this.secretKey = Keys.hmacShaKeyFor(actual.getBytes(StandardCharsets.UTF_8));
        this.ttlSeconds = ttlSeconds > 0 ? ttlSeconds : 86400L;
    }

    /**
     * 为指定民警身份主体签发 HS256 JWT 令牌。
     * <p>
     * 载荷规范：将 {@code userId} 写入标准 {@code sub} 字段，将单位路径、角色列表与审核管辖前缀写入自定义 Claims，
     * 便于下游服务无状态验签后直接执行 ABAC 权限过滤而无需回查用户库。
     *
     * @param principal 已认证的民警身份主体
     * @return 紧凑格式（Header.Payload.Signature）的 JWT 字符串（不含 {@code Bearer } 前缀）
     */
    public String createToken(PolicePrincipal principal) {
        Instant now = Instant.now();
        return Jwts.builder()
                .subject(principal.userId())
                .claim("userName", principal.userName())
                .claim("orgId", principal.orgId())
                .claim("orgName", principal.orgName())
                .claim("orgPath", principal.orgPath())
                .claim("roles", principal.roles())
                // 将 null 规整为空串，确保基层民警与市局审核员的 Claim 结构稳定一致
                .claim("auditOrgPrefix", principal.auditOrgPrefix() == null ? "" : principal.auditOrgPrefix())
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plusSeconds(ttlSeconds)))
                .signWith(secretKey)
                .compact();
    }

    /**
     * 校验 JWT 签名与有效期，并还原为权威 {@link PolicePrincipal} 身份主体。
     * <p>
     * 若令牌被篡改、签名不匹配、格式非法或已过期，JJWT 将直接抛出 {@code JwtException}，由调用方过滤器统一拦截返回 401。
     *
     * @param rawToken 原始令牌字符串，兼容带 {@code "Bearer "} 前缀的 HTTP Header 值或纯 JWT 字符串
     * @return 经密码学验签可信的民警身份主体
     */
    @SuppressWarnings("unchecked")
    public PolicePrincipal parseToken(String rawToken) {
        // 1. 兼容处理 "Bearer <token>" 请求头格式与纯令牌字符串
        String token = rawToken != null && rawToken.startsWith("Bearer ")
                ? rawToken.substring(7).trim()
                : rawToken;
        // 2. 使用共享密钥执行签名校验与过期时间校验，解析可信 Claims 载荷
        Claims claims = Jwts.parser()
                .verifyWith(secretKey)
                .build()
                .parseSignedClaims(token)
                .getPayload();

        // 3. 还原不可变 PolicePrincipal；roles 缺失时兜底空列表，保证下游 isCityAuditor / canAccessCase 空安全
        List<String> roles = claims.get("roles", List.class);
        return new PolicePrincipal(
                claims.getSubject(),
                claims.get("userName", String.class),
                claims.get("orgId", String.class),
                claims.get("orgName", String.class),
                claims.get("orgPath", String.class),
                roles == null ? List.of() : roles,
                claims.get("auditOrgPrefix", String.class)
        );
    }
}
