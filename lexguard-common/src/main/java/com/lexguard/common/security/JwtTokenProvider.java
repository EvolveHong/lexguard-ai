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
 * 统一 HS256 JWT 签发与验签工具（8081 与 8082 共用密钥，保证跨服务 MCP 验签一致）。
 */
public class JwtTokenProvider {

    public static final String DEFAULT_DEV_SECRET = "LexGuard-AI-2026-Dev-Jwt-Secret-Key-At-Least-32-Bytes!!";

    private final SecretKey secretKey;
    private final long ttlSeconds;

    public JwtTokenProvider(String secret, long ttlSeconds) {
        String actual = (secret == null || secret.length() < 32) ? DEFAULT_DEV_SECRET : secret;
        this.secretKey = Keys.hmacShaKeyFor(actual.getBytes(StandardCharsets.UTF_8));
        this.ttlSeconds = ttlSeconds > 0 ? ttlSeconds : 86400L;
    }

    public String createToken(PolicePrincipal principal) {
        Instant now = Instant.now();
        return Jwts.builder()
                .subject(principal.userId())
                .claim("userName", principal.userName())
                .claim("orgId", principal.orgId())
                .claim("orgName", principal.orgName())
                .claim("orgPath", principal.orgPath())
                .claim("roles", principal.roles())
                .claim("auditOrgPrefix", principal.auditOrgPrefix() == null ? "" : principal.auditOrgPrefix())
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plusSeconds(ttlSeconds)))
                .signWith(secretKey)
                .compact();
    }

    @SuppressWarnings("unchecked")
    public PolicePrincipal parseToken(String rawToken) {
        String token = rawToken != null && rawToken.startsWith("Bearer ")
                ? rawToken.substring(7).trim()
                : rawToken;
        Claims claims = Jwts.parser()
                .verifyWith(secretKey)
                .build()
                .parseSignedClaims(token)
                .getPayload();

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
