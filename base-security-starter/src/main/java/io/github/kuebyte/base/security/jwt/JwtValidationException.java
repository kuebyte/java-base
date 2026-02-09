package io.github.kuebyte.base.security.jwt;

import io.github.kuebyte.base.core.exception.BusinessException;
import io.github.kuebyte.base.core.exception.ErrorCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * JWT 验签与解析异常，继承 {@link BusinessException}（HTTP 401），
 * 并提供结构化失败分类以便调用方区分过期、令牌类型错误或签名/格式无效。
 */
@Getter
public class JwtValidationException extends BusinessException {

    /**
     * JWT 校验失败细分原因。
     */
    @Getter
    @RequiredArgsConstructor
    public enum FailureReason {
        /**
         * 格式错误、算法非法、签名无效或必要声明缺失
         */
        INVALID_TOKEN("invalid_token"),
        /**
         * 令牌已超过有效期
         */
        EXPIRED_TOKEN("expired_token"),
        /**
         * token_type 与期望类型不匹配（例如将 refresh token 用于业务接口）
         */
        WRONG_TOKEN_TYPE("wrong_token_type");

        private final String code;
    }

    private final FailureReason failureReason;

    public JwtValidationException(FailureReason failureReason, String message) {
        this(failureReason, message, null);
    }

    public JwtValidationException(FailureReason failureReason, String message, Throwable cause) {
        super(
                ErrorCode.UNAUTHORIZED.getHttpStatus(),
                ErrorCode.UNAUTHORIZED.getCode(),
                (message != null && !message.isBlank()) ? message : ErrorCode.UNAUTHORIZED.getMessage(),
                failureReason != null ? failureReason.getCode() : FailureReason.INVALID_TOKEN.getCode(),
                cause
        );
        this.failureReason = failureReason != null ? failureReason : FailureReason.INVALID_TOKEN;
    }

    /**
     * 是否因令牌过期导致校验失败。
     */
    public boolean isExpired() {
        return failureReason == FailureReason.EXPIRED_TOKEN;
    }

    /**
     * 是否因令牌类型不匹配导致校验失败。
     */
    public boolean isWrongTokenType() {
        return failureReason == FailureReason.WRONG_TOKEN_TYPE;
    }

    /**
     * 是否因格式、签名或声明非法导致校验失败。
     */
    public boolean isInvalidToken() {
        return failureReason == FailureReason.INVALID_TOKEN;
    }
}
