package io.github.kuebyte.base.security.jwt;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.crypto.MACVerifier;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.github.kuebyte.base.security.context.UserContext;

import java.text.ParseException;
import java.time.Instant;
import java.util.Date;

/**
 * 基于 Nimbus JOSE+JWT 的 HS256 本地验签器：
 * <ul>
 *     <li>强制要求 HS256 密钥不少于 32 字节（256 bit），完全交由 Nimbus {@link MACVerifier} 校验；</li>
 *     <li>仅接受 {@code HS256} 算法，严格拒绝 {@code alg=none} 或算法替换攻击；</li>
 *     <li>强制校验 {@code exp} 未过期、{@code nbf}（允许时钟偏移）、{@code uid > 0}、{@code jti} 非空及 {@code token_type} 合法。</li>
 * </ul>
 */
public class JwtTokenVerifier {

    private static final long DEFAULT_CLOCK_SKEW_SECONDS = 5L;

    private final byte[] secretBytes;
    private final String expectedIssuer;
    private final long clockSkewSeconds;

    public JwtTokenVerifier(String secret) {
        this(secret, null, DEFAULT_CLOCK_SKEW_SECONDS);
    }

    public JwtTokenVerifier(String secret, String expectedIssuer) {
        this(secret, expectedIssuer, DEFAULT_CLOCK_SKEW_SECONDS);
    }

    public JwtTokenVerifier(String secret, String expectedIssuer, long clockSkewSeconds) {
        this.secretBytes = JwtTokenProvider.validateSecret(secret);
        this.expectedIssuer = (expectedIssuer != null && !expectedIssuer.isBlank()) ? expectedIssuer.trim() : null;
        this.clockSkewSeconds = Math.max(0L, clockSkewSeconds);
    }

    /**
     * 从 Authorization 请求头或纯 token 字符串中提取 JWT 文本，拒绝 Basic 等非 Bearer 方案。
     */
    public static String extractBearerToken(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new JwtValidationException(JwtValidationException.FailureReason.INVALID_TOKEN, "token 不能为空");
        }
        String trimmed = raw.trim();
        int spaceIdx = trimmed.indexOf(' ');
        if (spaceIdx > 0) {
            String scheme = trimmed.substring(0, spaceIdx);
            if (!"Bearer".equalsIgnoreCase(scheme)) {
                throw new JwtValidationException(
                        JwtValidationException.FailureReason.INVALID_TOKEN,
                        "不支持的认证方案: " + scheme
                );
            }
            String token = trimmed.substring(spaceIdx + 1).trim();
            if (token.isEmpty()) {
                throw new JwtValidationException(
                        JwtValidationException.FailureReason.INVALID_TOKEN,
                        "Bearer token 不能为空"
                );
            }
            return token;
        }
        return trimmed;
    }

    /**
     * 解析并校验 HS256 JWT（同时兼容 access 与 refresh 两种类型）。
     */
    public JwtClaims parseToken(String rawToken) {
        String token = extractBearerToken(rawToken);
        SignedJWT signedJwt;
        try {
            signedJwt = SignedJWT.parse(token);
        } catch (ParseException ex) {
            throw new JwtValidationException(JwtValidationException.FailureReason.INVALID_TOKEN, "JWT 格式无效", ex);
        }

        if (!JWSAlgorithm.HS256.equals(signedJwt.getHeader().getAlgorithm())) {
            throw new JwtValidationException(
                    JwtValidationException.FailureReason.INVALID_TOKEN,
                    "不支持的 JWT 签名算法: " + signedJwt.getHeader().getAlgorithm()
            );
        }

        if (!verifySignature(signedJwt)) {
            throw new JwtValidationException(JwtValidationException.FailureReason.INVALID_TOKEN, "JWT 签名校验失败");
        }

        JWTClaimsSet claimsSet;
        try {
            claimsSet = signedJwt.getJWTClaimsSet();
        } catch (ParseException ex) {
            throw new JwtValidationException(JwtValidationException.FailureReason.INVALID_TOKEN, "解析 JWT 载荷失败", ex);
        }

        Date expiration = claimsSet.getExpirationTime();
        if (expiration == null) {
            throw new JwtValidationException(JwtValidationException.FailureReason.INVALID_TOKEN, "JWT 缺少 exp 过期声明");
        }
        Instant now = Instant.now();
        if (!expiration.toInstant().isAfter(now)) {
            throw new JwtValidationException(JwtValidationException.FailureReason.EXPIRED_TOKEN, "token 已过期");
        }

        Date notBefore = claimsSet.getNotBeforeTime();
        if (notBefore != null && notBefore.toInstant().isAfter(now.plusSeconds(clockSkewSeconds))) {
            throw new JwtValidationException(JwtValidationException.FailureReason.INVALID_TOKEN, "token 尚未生效");
        }

        if (expectedIssuer != null && !expectedIssuer.equals(claimsSet.getIssuer())) {
            throw new JwtValidationException(JwtValidationException.FailureReason.INVALID_TOKEN, "JWT 签发者不匹配");
        }

        long userId = parsePositiveLongClaim(claimsSet.getClaim(JwtTokenProvider.CLAIM_UID));
        String jti = claimsSet.getJWTID();
        if (userId <= 0L || jti == null || jti.isBlank()) {
            throw new JwtValidationException(JwtValidationException.FailureReason.INVALID_TOKEN, "JWT 缺少有效的 uid 或 jti");
        }

        String tokenType = stringClaim(claimsSet.getClaim(JwtTokenProvider.CLAIM_TOKEN_TYPE));
        if (!JwtClaims.TOKEN_TYPE_ACCESS.equals(tokenType) && !JwtClaims.TOKEN_TYPE_REFRESH.equals(tokenType)) {
            throw new JwtValidationException(
                    JwtValidationException.FailureReason.WRONG_TOKEN_TYPE,
                    "无效的 token_type: " + tokenType
            );
        }

        long rawSpaceId = parsePositiveLongClaim(claimsSet.getClaim(JwtTokenProvider.CLAIM_SPACE_ID));
        Long spaceId = rawSpaceId > 0L ? rawSpaceId : null;

        return new JwtClaims(
                userId,
                spaceId,
                stringClaim(claimsSet.getClaim(JwtTokenProvider.CLAIM_USERNAME)),
                stringClaim(claimsSet.getClaim(JwtTokenProvider.CLAIM_ROLE)),
                tokenType,
                jti,
                claimsSet.getIssuer(),
                claimsSet.getSubject(),
                claimsSet.getIssueTime() != null ? claimsSet.getIssueTime().toInstant() : null,
                notBefore != null ? notBefore.toInstant() : null,
                expiration.toInstant()
        );
    }

    /**
     * 校验 Access Token（拒绝将 refresh token 用于业务接口鉴权）。
     */
    public JwtClaims verifyAccessToken(String rawToken) {
        JwtClaims claims = parseToken(rawToken);
        if (!JwtClaims.TOKEN_TYPE_ACCESS.equals(claims.tokenType())) {
            throw new JwtValidationException(
                    JwtValidationException.FailureReason.WRONG_TOKEN_TYPE,
                    "期望 access token，实际为: " + claims.tokenType()
            );
        }
        return claims;
    }

    /**
     * 校验 Refresh Token。
     */
    public JwtClaims verifyRefreshToken(String rawToken) {
        JwtClaims claims = parseToken(rawToken);
        if (!JwtClaims.TOKEN_TYPE_REFRESH.equals(claims.tokenType())) {
            throw new JwtValidationException(
                    JwtValidationException.FailureReason.WRONG_TOKEN_TYPE,
                    "期望 refresh token，实际为: " + claims.tokenType()
            );
        }
        return claims;
    }

    /**
     * 校验 Access Token 并直接构造已认证的不可变 {@link UserContext}。
     */
    public UserContext verifyToUserContext(String rawAuthorization, Long overrideSpaceId) {
        String token = extractBearerToken(rawAuthorization);
        JwtClaims claims = verifyAccessToken(token);
        return UserContext.fromClaims(claims, token, overrideSpaceId);
    }

    private boolean verifySignature(SignedJWT signedJwt) {
        try {
            return signedJwt.verify(new MACVerifier(secretBytes));
        } catch (JOSEException ex) {
            return false;
        }
    }

    private static long parsePositiveLongClaim(Object rawValue) {
        if (rawValue == null) {
            return 0L;
        }
        if (rawValue instanceof Number number) {
            long value = number.longValue();
            return value > 0L ? value : 0L;
        }
        if (rawValue instanceof String str) {
            String trimmed = str.trim();
            if (trimmed.isEmpty()) {
                return 0L;
            }
            try {
                long value = Long.parseLong(trimmed);
                return value > 0L ? value : 0L;
            } catch (NumberFormatException ex) {
                return 0L;
            }
        }
        return 0L;
    }

    private static String stringClaim(Object raw) {
        return raw != null ? raw.toString() : "";
    }
}
