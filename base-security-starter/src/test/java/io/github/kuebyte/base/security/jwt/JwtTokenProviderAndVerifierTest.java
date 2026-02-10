package io.github.kuebyte.base.security.jwt;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.PlainHeader;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.PlainJWT;
import com.nimbusds.jwt.SignedJWT;
import io.github.kuebyte.base.core.exception.BusinessException;
import io.github.kuebyte.base.security.context.UserContext;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Date;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * HS256 JWT 签发器与本地验签器单元测试：覆盖 >=32 字节密钥强约束、字符串 uid/space_id、过期、错类型及算法安全校验。
 */
class JwtTokenProviderAndVerifierTest {

    private static final String SECRET = "dev-only-change-me-jwt-secret-32chars";
    private static final String OTHER_SECRET = "another-valid-secret-key-at-least-32-bytes";
    private static final String ISSUER = "auth-service";
    private static final long BIG_UID = 9007199254740993L; // 2^53 + 1
    private static final long BIG_SPACE_ID = 9007199254740999L;

    @Test
    void shouldRejectBlankOrShortSecretsUnder32Bytes() {
        assertThatThrownBy(() -> new JwtTokenProvider(null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new JwtTokenProvider("   "))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new JwtTokenProvider("short-secret-under-32-bytes"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("32");

        assertThatThrownBy(() -> new JwtTokenVerifier("short-secret-under-32-bytes"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("32");
    }

    @Test
    void shouldSignAndVerifyAccessTokenWithStringUidAndSpaceId() throws Exception {
        JwtTokenProvider provider = new JwtTokenProvider(SECRET, ISSUER);
        JwtTokenVerifier verifier = new JwtTokenVerifier(SECRET, ISSUER);

        String token = provider.signAccessToken(BIG_UID, BIG_SPACE_ID, "alice", "creator", Duration.ofHours(1));

        // 核验底层 JSON 载荷中 uid 与 space_id 均为字符串，防大整数前端精度丢失
        SignedJWT parsedJwt = SignedJWT.parse(token);
        JsonNode payload = new ObjectMapper().readTree(parsedJwt.getPayload().toString());
        assertThat(payload.get("uid").isTextual()).isTrue();
        assertThat(payload.get("uid").asText()).isEqualTo("9007199254740993");
        assertThat(payload.get("space_id").isTextual()).isTrue();
        assertThat(payload.get("space_id").asText()).isEqualTo("9007199254740999");
        assertThat(payload.get("username").asText()).isEqualTo("alice");
        assertThat(payload.get("role").asText()).isEqualTo("creator");
        assertThat(payload.get("token_type").asText()).isEqualTo("access");
        assertThat(payload.get("iss").asText()).isEqualTo(ISSUER);
        assertThat(payload.get("jti").asText()).isNotBlank();

        // 验证带 Bearer 前缀（不区分大小写）的验签与 UserContext 转换
        JwtClaims claims = verifier.verifyAccessToken("bearer " + token);
        assertThat(claims.userId()).isEqualTo(BIG_UID);
        assertThat(claims.spaceId()).isEqualTo(BIG_SPACE_ID);
        assertThat(claims.username()).isEqualTo("alice");
        assertThat(claims.role()).isEqualTo("creator");
        assertThat(claims.tokenType()).isEqualTo(JwtClaims.TOKEN_TYPE_ACCESS);

        UserContext ctx = verifier.verifyToUserContext("Bearer " + token, 888L);
        assertThat(ctx.isAuthenticated()).isTrue();
        assertThat(ctx.getUserId()).isEqualTo(BIG_UID);
        assertThat(ctx.getSpaceId()).isEqualTo(888L);
        assertThat(ctx.getToken()).isEqualTo(token);
        assertThat(ctx.getRawAuthorization()).isEqualTo("Bearer " + token);
        assertThat(ctx.getTokenId()).isEqualTo(claims.jti());
    }

    @Test
    void shouldRejectRefreshTokenForAccessVerification() {
        JwtTokenProvider provider = new JwtTokenProvider(SECRET, ISSUER);
        JwtTokenVerifier verifier = new JwtTokenVerifier(SECRET, ISSUER);

        String refreshToken = provider.signRefreshToken(10001L, "bob", "user", Duration.ofDays(7));

        assertThatThrownBy(() -> verifier.verifyAccessToken(refreshToken))
                .isInstanceOf(JwtValidationException.class)
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> {
                    JwtValidationException jve = (JwtValidationException) ex;
                    assertThat(jve.isWrongTokenType()).isTrue();
                    assertThat(jve.getHttpStatus()).isEqualTo(401);
                    assertThat(jve.getReason()).isEqualTo("wrong_token_type");
                });

        JwtClaims parsedRefresh = verifier.verifyRefreshToken(refreshToken);
        assertThat(parsedRefresh.userId()).isEqualTo(10001L);
        assertThat(parsedRefresh.tokenType()).isEqualTo(JwtClaims.TOKEN_TYPE_REFRESH);
    }

    @Test
    void shouldRejectExpiredTokenWrongSecretWrongIssuerAndUnsignedAlgNone() {
        JwtTokenProvider provider = new JwtTokenProvider(SECRET, ISSUER);
        JwtTokenVerifier verifier = new JwtTokenVerifier(SECRET, ISSUER);
        Instant now = Instant.now();

        String expiredToken = provider.signToken(new JwtClaims(
                10001L,
                "bob",
                "user",
                JwtClaims.TOKEN_TYPE_ACCESS,
                "jti-expired-1",
                ISSUER,
                "10001",
                now.minusSeconds(120),
                now.minusSeconds(120),
                now.minusSeconds(60)
        ));

        assertThatThrownBy(() -> verifier.verifyAccessToken(expiredToken))
                .isInstanceOf(JwtValidationException.class)
                .satisfies(ex -> {
                    JwtValidationException jve = (JwtValidationException) ex;
                    assertThat(jve.isExpired()).isTrue();
                    assertThat(jve.getReason()).isEqualTo("expired_token");
                });

        String validToken = provider.signAccessToken(10001L, "bob", "user", Duration.ofHours(1));

        // 密钥不匹配
        JwtTokenVerifier otherSecretVerifier = new JwtTokenVerifier(OTHER_SECRET, ISSUER);
        assertThatThrownBy(() -> otherSecretVerifier.verifyAccessToken(validToken))
                .isInstanceOf(JwtValidationException.class)
                .satisfies(ex -> assertThat(((JwtValidationException) ex).isInvalidToken()).isTrue());

        // 签发者不匹配
        JwtTokenVerifier wrongIssuerVerifier = new JwtTokenVerifier(SECRET, "another-issuer");
        assertThatThrownBy(() -> wrongIssuerVerifier.verifyAccessToken(validToken))
                .isInstanceOf(JwtValidationException.class);

        // 非 Bearer 方案拒绝
        assertThatThrownBy(() -> verifier.verifyAccessToken("Basic dXNlcjpwYXNz"))
                .isInstanceOf(JwtValidationException.class);

        // alg=none 未签名令牌拒绝
        PlainJWT unsigned = new PlainJWT(
                new PlainHeader(),
                new JWTClaimsSet.Builder()
                        .claim("uid", "10001")
                        .claim("token_type", "access")
                        .jwtID("jti-plain")
                        .expirationTime(Date.from(now.plusSeconds(3600)))
                        .build()
        );
        assertThatThrownBy(() -> verifier.verifyAccessToken(unsigned.serialize()))
                .isInstanceOf(JwtValidationException.class);
    }
}
