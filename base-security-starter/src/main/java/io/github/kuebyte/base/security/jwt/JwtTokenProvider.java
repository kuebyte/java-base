package io.github.kuebyte.base.security.jwt;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.UUID;

/**
 * 基于 Nimbus JOSE+JWT 的 HS256 令牌签发器：
 * <ul>
 *     <li>强制校验 HS256 密钥不少于 32 字节（256 bit），彻底消除短密钥手写 HMAC 分支；</li>
 *     <li>{@code uid} 与可选 {@code space_id} 统一序列化为 JSON 字符串，避免大整数在跨端解析时丢精度。</li>
 * </ul>
 */
public class JwtTokenProvider {

    /**
     * HS256 算法最小安全密钥长度（字节）
     */
    public static final int MIN_HS256_SECRET_BYTES = 32;

    static final String CLAIM_UID = "uid";
    static final String CLAIM_SPACE_ID = "space_id";
    static final String CLAIM_USERNAME = "username";
    static final String CLAIM_ROLE = "role";
    static final String CLAIM_TOKEN_TYPE = "token_type";

    private static final Duration DEFAULT_ACCESS_TTL = Duration.ofHours(24);
    private static final Duration DEFAULT_REFRESH_TTL = Duration.ofDays(7);

    private final byte[] secretBytes;
    private final String defaultIssuer;
    private final Duration defaultAccessTtl;
    private final Duration defaultRefreshTtl;

    public JwtTokenProvider(String secret) {
        this(secret, null, DEFAULT_ACCESS_TTL, DEFAULT_REFRESH_TTL);
    }

    public JwtTokenProvider(String secret, String defaultIssuer) {
        this(secret, defaultIssuer, DEFAULT_ACCESS_TTL, DEFAULT_REFRESH_TTL);
    }

    public JwtTokenProvider(
            String secret,
            String defaultIssuer,
            Duration defaultAccessTtl,
            Duration defaultRefreshTtl
    ) {
        this.secretBytes = validateSecret(secret);
        this.defaultIssuer = (defaultIssuer != null && !defaultIssuer.isBlank()) ? defaultIssuer.trim() : null;
        this.defaultAccessTtl = (defaultAccessTtl != null && !defaultAccessTtl.isNegative() && !defaultAccessTtl.isZero())
                ? defaultAccessTtl : DEFAULT_ACCESS_TTL;
        this.defaultRefreshTtl = (defaultRefreshTtl != null && !defaultRefreshTtl.isNegative() && !defaultRefreshTtl.isZero())
                ? defaultRefreshTtl : DEFAULT_REFRESH_TTL;
    }

    /**
     * 校验 HS256 密钥非空且 UTF-8 字节长度不少于 32 字节。
     */
    static byte[] validateSecret(String secret) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalArgumentException("JWT 密钥不能为空");
        }
        byte[] bytes = secret.getBytes(StandardCharsets.UTF_8);
        if (bytes.length < MIN_HS256_SECRET_BYTES) {
            throw new IllegalArgumentException(
                    "HS256 JWT 密钥长度不足：至少需要 " + MIN_HS256_SECRET_BYTES + " 字节，实际为 " + bytes.length + " 字节");
        }
        return bytes;
    }

    /**
     * 使用默认有效期签发标准 Access Token。
     */
    public String signAccessToken(long userId, String username, String role) {
        return signAccessToken(userId, null, username, role, defaultAccessTtl);
    }

    /**
     * 按指定有效期签发标准 Access Token。
     */
    public String signAccessToken(long userId, String username, String role, Duration ttl) {
        return signAccessToken(userId, null, username, role, ttl);
    }

    /**
     * 按指定空间与有效期签发标准 Access Token。
     */
    public String signAccessToken(long userId, Long spaceId, String username, String role, Duration ttl) {
        return signToken(userId, spaceId, username, role, JwtClaims.TOKEN_TYPE_ACCESS, ttl, UUID.randomUUID().toString());
    }

    /**
     * 使用默认有效期签发标准 Refresh Token。
     */
    public String signRefreshToken(long userId, String username, String role) {
        return signRefreshToken(userId, null, username, role, defaultRefreshTtl);
    }

    /**
     * 按指定有效期签发标准 Refresh Token。
     */
    public String signRefreshToken(long userId, String username, String role, Duration ttl) {
        return signRefreshToken(userId, null, username, role, ttl);
    }

    /**
     * 按指定空间与有效期签发标准 Refresh Token。
     */
    public String signRefreshToken(long userId, Long spaceId, String username, String role, Duration ttl) {
        return signToken(userId, spaceId, username, role, JwtClaims.TOKEN_TYPE_REFRESH, ttl, UUID.randomUUID().toString());
    }

    /**
     * 按完整参数签发 HS256 JWT。
     */
    public String signToken(
            long userId,
            Long spaceId,
            String username,
            String role,
            String tokenType,
            Duration ttl,
            String jti
    ) {
        if (userId <= 0L) {
            throw new IllegalArgumentException("userId 必须大于 0");
        }
        if (ttl == null) {
            throw new IllegalArgumentException("ttl 不能为空");
        }
        Instant now = Instant.now();
        String resolvedJti = (jti != null && !jti.isBlank()) ? jti.trim() : UUID.randomUUID().toString();
        Long normalizedSpaceId = (spaceId != null && spaceId > 0L) ? spaceId : null;
        JwtClaims claims = new JwtClaims(
                userId,
                normalizedSpaceId,
                username != null ? username : "",
                role != null ? role : "user",
                tokenType != null ? tokenType : JwtClaims.TOKEN_TYPE_ACCESS,
                resolvedJti,
                defaultIssuer,
                Long.toString(userId),
                now,
                now,
                now.plus(ttl)
        );
        return signToken(claims);
    }

    /**
     * 按指定 {@link JwtClaims} 签发 HS256 JWT（支持测试中构造过期或自定义时间声明的令牌）。
     */
    public String signToken(JwtClaims claims) {
        if (claims == null || claims.userId() <= 0L) {
            throw new IllegalArgumentException("claims 或 userId 无效");
        }
        String resolvedJti = (claims.jti() != null && !claims.jti().isBlank())
                ? claims.jti().trim() : UUID.randomUUID().toString();
        JWTClaimsSet.Builder builder = new JWTClaimsSet.Builder()
                // 严格以字符串形式写入 uid，防止 64 位整数在前端解析时发生精度丢失
                .claim(CLAIM_UID, Long.toString(claims.userId()))
                .claim(CLAIM_ROLE, claims.role() != null ? claims.role() : "")
                .claim(CLAIM_TOKEN_TYPE, claims.tokenType() != null ? claims.tokenType() : JwtClaims.TOKEN_TYPE_ACCESS)
                .jwtID(resolvedJti)
                .subject(claims.subject() != null ? claims.subject() : Long.toString(claims.userId()));

        if (claims.spaceId() != null && claims.spaceId() > 0L) {
            builder.claim(CLAIM_SPACE_ID, Long.toString(claims.spaceId()));
        }
        if (claims.username() != null && !claims.username().isEmpty()) {
            builder.claim(CLAIM_USERNAME, claims.username());
        }
        String issuer = (claims.issuer() != null && !claims.issuer().isBlank()) ? claims.issuer().trim() : defaultIssuer;
        if (issuer != null && !issuer.isBlank()) {
            builder.issuer(issuer);
        }
        if (claims.issuedAt() != null) {
            builder.issueTime(Date.from(claims.issuedAt()));
        }
        if (claims.notBefore() != null) {
            builder.notBeforeTime(Date.from(claims.notBefore()));
        }
        if (claims.expiresAt() != null) {
            builder.expirationTime(Date.from(claims.expiresAt()));
        }

        JWSHeader header = new JWSHeader.Builder(JWSAlgorithm.HS256)
                .type(JOSEObjectType.JWT)
                .build();
        SignedJWT signedJwt = new SignedJWT(header, builder.build());
        try {
            signedJwt.sign(new MACSigner(secretBytes));
            return signedJwt.serialize();
        } catch (JOSEException ex) {
            throw new IllegalStateException("签发 HS256 JWT 失败: " + ex.getMessage(), ex);
        }
    }
}
