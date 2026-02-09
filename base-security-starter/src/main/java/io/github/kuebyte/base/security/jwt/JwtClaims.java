package io.github.kuebyte.base.security.jwt;

import java.time.Instant;

/**
 * 标准 HS256 JWT 载荷声明：
 * <ul>
 *     <li>{@code uid} 与可选 {@code space_id} 在令牌中均采用 JSON 字符串表示，防止前端大整数精度丢失；</li>
 *     <li>携带 {@code username}、{@code role}、{@code token_type}、{@code jti}、{@code iss}、{@code sub}、{@code iat}、{@code nbf}、{@code exp}。</li>
 * </ul>
 */
public record JwtClaims(
        long userId,
        Long spaceId,
        String username,
        String role,
        String tokenType,
        String jti,
        String issuer,
        String subject,
        Instant issuedAt,
        Instant notBefore,
        Instant expiresAt
) {

    /**
     * 访问令牌类型标识
     */
    public static final String TOKEN_TYPE_ACCESS = "access";

    /**
     * 刷新令牌类型标识
     */
    public static final String TOKEN_TYPE_REFRESH = "refresh";

    /**
     * 不携带空间 ID 声明的便捷构造方法。
     */
    public JwtClaims(
            long userId,
            String username,
            String role,
            String tokenType,
            String jti,
            String issuer,
            String subject,
            Instant issuedAt,
            Instant notBefore,
            Instant expiresAt
    ) {
        this(userId, null, username, role, tokenType, jti, issuer, subject, issuedAt, notBefore, expiresAt);
    }
}
