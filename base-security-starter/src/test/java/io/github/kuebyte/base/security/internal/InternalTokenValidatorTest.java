package io.github.kuebyte.base.security.internal;

import io.github.kuebyte.base.core.exception.BusinessException;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 内部服务调用令牌校验器单元测试：覆盖恒定时间比对、单一共享令牌、多服务凭证、自定义服务头名与别名归一化。
 */
class InternalTokenValidatorTest {

    @Test
    void shouldValidateSingleSharedInternalToken() {
        InternalTokenValidator validator = new InternalTokenValidator("secret-internal-token-123");

        assertThat(validator.hasSharedInternalToken()).isTrue();
        assertThat(validator.getServiceNameHeader()).isEqualTo(SecurityHeaders.HEADER_SERVICE_NAME);
        assertThat(validator.getServiceTokenHeader()).isEqualTo(SecurityHeaders.HEADER_SERVICE_TOKEN);
        assertThat(validator.isValidToken("secret-internal-token-123")).isTrue();
        assertThat(validator.isValidToken("  secret-internal-token-123  ")).isTrue();
        assertThat(validator.isValidToken("wrong-token")).isFalse();
        assertThat(validator.isValidToken("")).isFalse();
        assertThat(validator.isValidToken(null)).isFalse();

        validator.requireValidToken("secret-internal-token-123");

        assertThatThrownBy(() -> validator.requireValidToken("wrong-token"))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getHttpStatus()).isEqualTo(401));
    }

    @Test
    void shouldFailClosedWhenSharedTokenUnconfigured() {
        InternalTokenValidator validator = new InternalTokenValidator("");

        assertThat(validator.hasSharedInternalToken()).isFalse();
        assertThat(validator.isValidToken("anything")).isFalse();
        assertThatThrownBy(() -> validator.requireValidToken("anything"))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getHttpStatus()).isEqualTo(401));
    }

    @Test
    void shouldValidateMultiServiceCredentialsWithConfiguredAliasesAndCustomHeaders() {
        InternalTokenValidator validator = new InternalTokenValidator(
                "shared-token",
                Map.of(
                        "api-gateway", "gw-secret-token",
                        "worker-service", "wk-secret-token"
                ),
                Map.of("gateway", "api-gateway"),
                "X-Custom-Service-Name",
                "X-Custom-Service-Token"
        );

        assertThat(validator.getServiceNameHeader()).isEqualTo("X-Custom-Service-Name");
        assertThat(validator.getServiceTokenHeader()).isEqualTo("X-Custom-Service-Token");
        assertThat(validator.normalizeServiceName("gateway")).isEqualTo("api-gateway");
        assertThat(validator.normalizeServiceName("GATEWAY")).isEqualTo("api-gateway");
        assertThat(validator.normalizeServiceName("worker-service")).isEqualTo("worker-service");

        assertThat(validator.isValidServiceCredential("gateway", "gw-secret-token")).isTrue();
        assertThat(validator.isValidServiceCredential("api-gateway", "gw-secret-token")).isTrue();
        assertThat(validator.isValidServiceCredential("worker-service", "wk-secret-token")).isTrue();
        assertThat(validator.isValidServiceCredential("gateway", "wk-secret-token")).isFalse();
        assertThat(validator.isValidServiceCredential("unknown-service", "shared-token")).isFalse();

        assertThat(validator.requireValidServiceCredential("gateway", "gw-secret-token"))
                .isEqualTo("api-gateway");

        // 缺少请求头返回 401
        assertThatThrownBy(() -> validator.requireValidServiceCredential("", "gw-secret-token"))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getHttpStatus()).isEqualTo(401));

        // 凭证错误返回 403
        assertThatThrownBy(() -> validator.requireValidServiceCredential("gateway", "bad-token"))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getHttpStatus()).isEqualTo(403));
    }
}
