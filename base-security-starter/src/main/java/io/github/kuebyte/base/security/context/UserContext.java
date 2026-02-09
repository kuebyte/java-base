package io.github.kuebyte.base.security.context;

import io.github.kuebyte.base.security.internal.SecurityHeaders;
import io.github.kuebyte.base.security.jwt.JwtClaims;
import lombok.Builder;
import lombok.Value;

/**
 * 不可变当前请求用户上下文（统一供 Controller、Service 与 OpenFeign 拦截器读取）。
 */
@Value
@Builder(toBuilder = true)
public class UserContext {

    /**
     * 匿名未认证单例上下文
     */
    private static final UserContext ANONYMOUS = UserContext.builder()
            .authenticated(false)
            .build();

    /**
     * 当前用户 ID（匿名时为 null）
     */
    Long userId;

    /**
     * 当前业务空间 ID（未指定时为 null）
     */
    Long spaceId;

    /**
     * 当前用户角色标识
     */
    String role;

    /**
     * 当前用户名
     */
    String username;

    /**
     * 纯 JWT 令牌文本（不含 Bearer 前缀）
     */
    String token;

    /**
     * JWT 唯一标识（jti）
     */
    String tokenId;

    /**
     * 当前上下文是否已通过认证
     */
    boolean authenticated;

    /**
     * 返回标准 {@code Authorization} 请求头值（自动补齐 {@code Bearer } 前缀；无令牌时返回 null）。
     */
    public String getRawAuthorization() {
        if (token == null || token.isBlank()) {
            return null;
        }
        String trimmed = token.trim();
        if (trimmed.regionMatches(true, 0, SecurityHeaders.BEARER_PREFIX, 0, SecurityHeaders.BEARER_PREFIX.length())) {
            return trimmed;
        }
        return SecurityHeaders.BEARER_PREFIX + trimmed;
    }

    /**
     * 获取匿名未认证上下文实例。
     */
    public static UserContext anonymous() {
        return ANONYMOUS;
    }

    /**
     * 由已校验的 {@link JwtClaims} 构造已认证的不可变 {@link UserContext}。
     *
     * @param claims           已校验的 JWT 载荷
     * @param rawTokenOrHeader 原始 token 或带 Bearer 前缀的 Authorization 请求头
     * @param overrideSpaceId  来自请求头或业务上下文的覆盖空间 ID（为正数时优先于 JWT 声明）
     */
    public static UserContext fromClaims(JwtClaims claims, String rawTokenOrHeader, Long overrideSpaceId) {
        if (claims == null) {
            throw new IllegalArgumentException("claims 不能为空");
        }
        Long resolvedSpaceId = (overrideSpaceId != null && overrideSpaceId > 0L)
                ? overrideSpaceId
                : claims.spaceId();
        String pureToken = stripBearerPrefix(rawTokenOrHeader);
        return UserContext.builder()
                .userId(claims.userId())
                .spaceId(resolvedSpaceId)
                .role(claims.role())
                .username(claims.username())
                .token(pureToken)
                .tokenId(claims.jti())
                .authenticated(true)
                .build();
    }

    private static String stripBearerPrefix(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.regionMatches(true, 0, SecurityHeaders.BEARER_PREFIX, 0, SecurityHeaders.BEARER_PREFIX.length())) {
            String stripped = trimmed.substring(SecurityHeaders.BEARER_PREFIX.length()).trim();
            return stripped.isEmpty() ? null : stripped;
        }
        return trimmed;
    }
}
