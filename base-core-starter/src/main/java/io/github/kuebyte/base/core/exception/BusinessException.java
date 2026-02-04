package io.github.kuebyte.base.core.exception;

import lombok.Getter;

import java.util.Objects;

/**
 * 统一业务异常，携带 HTTP 状态码、业务错误码、可选机器可读 reason 标签及限流退避时长。
 * <p>
 * 支持传入通用 {@link ErrorCode} 或各微服务自定义的 {@link IErrorCode} 枚举。
 */
@Getter
public class BusinessException extends RuntimeException {

    private final int httpStatus;
    private final int code;
    private final String reason;
    private final Long retryAfterMs;
    private final IErrorCode errorCode;

    public BusinessException(ErrorCode errorCode) {
        this((IErrorCode) errorCode);
    }

    public BusinessException(ErrorCode errorCode, String message) {
        this((IErrorCode) errorCode, message);
    }

    public BusinessException(ErrorCode errorCode, String message, String reason) {
        this((IErrorCode) errorCode, message, reason);
    }

    public BusinessException(IErrorCode errorCode) {
        this(errorCode, null, null, null);
    }

    public BusinessException(IErrorCode errorCode, String message) {
        this(errorCode, message, null, null);
    }

    public BusinessException(IErrorCode errorCode, String message, String reason) {
        this(errorCode, message, reason, null);
    }

    public BusinessException(IErrorCode errorCode, String message, String reason, Throwable cause) {
        this(
                requireErrorCode(errorCode).getHttpStatus(),
                errorCode.getCode(),
                resolveMessage(errorCode, message),
                resolveReason(errorCode, reason),
                null,
                errorCode,
                cause
        );
    }

    public BusinessException(IErrorCode errorCode, int httpStatus) {
        this(errorCode, httpStatus, null, null, null);
    }

    public BusinessException(IErrorCode errorCode, int httpStatus, String message) {
        this(errorCode, httpStatus, message, null, null);
    }

    public BusinessException(IErrorCode errorCode, int httpStatus, String message, String reason) {
        this(errorCode, httpStatus, message, reason, null);
    }

    public BusinessException(IErrorCode errorCode, int httpStatus, String message, String reason, Throwable cause) {
        this(
                httpStatus,
                requireErrorCode(errorCode).getCode(),
                resolveMessage(errorCode, message),
                resolveReason(errorCode, reason),
                null,
                errorCode,
                cause
        );
    }

    public BusinessException(int httpStatus, int code, String message) {
        this(httpStatus, code, message, null, null);
    }

    public BusinessException(int httpStatus, int code, String message, String reason) {
        this(httpStatus, code, message, reason, null);
    }

    public BusinessException(int httpStatus, int code, String message, String reason, Throwable cause) {
        this(httpStatus, code, message, normalizeReason(reason), null, null, cause);
    }

    public BusinessException(
            int httpStatus,
            int code,
            String message,
            String reason,
            Long retryAfterMs,
            Throwable cause
    ) {
        this(httpStatus, code, message, normalizeReason(reason), retryAfterMs, null, cause);
    }

    private BusinessException(
            int httpStatus,
            int code,
            String message,
            String reason,
            Long retryAfterMs,
            IErrorCode errorCode,
            Throwable cause
    ) {
        super(message, cause);
        this.httpStatus = httpStatus;
        this.code = code;
        this.reason = reason;
        this.retryAfterMs = retryAfterMs;
        this.errorCode = errorCode;
    }

    public static BusinessException badRequest(String message) {
        return new BusinessException(ErrorCode.BAD_REQUEST, message, "invalid_params");
    }

    public static BusinessException unauthorized(String message) {
        return new BusinessException(ErrorCode.UNAUTHORIZED, message, "unauthorized");
    }

    public static BusinessException forbidden(String message) {
        return new BusinessException(ErrorCode.FORBIDDEN, message, "forbidden");
    }

    public static BusinessException notFound(String message) {
        return new BusinessException(ErrorCode.NOT_FOUND, message, "not_found");
    }

    public static BusinessException conflict(String message) {
        return new BusinessException(ErrorCode.CONFLICT, message, "conflict");
    }

    public static BusinessException tooManyRequests(String message) {
        return new BusinessException(ErrorCode.TOO_MANY_REQUESTS, message, "rate_limited");
    }

    public static BusinessException tooManyRequests(String message, long retryAfterMs) {
        return new BusinessException(
                ErrorCode.TOO_MANY_REQUESTS.getHttpStatus(),
                ErrorCode.TOO_MANY_REQUESTS.getCode(),
                resolveMessage(ErrorCode.TOO_MANY_REQUESTS, message),
                ErrorCode.TOO_MANY_REQUESTS.getReason(),
                Math.max(retryAfterMs, 0L),
                ErrorCode.TOO_MANY_REQUESTS,
                null
        );
    }

    public static BusinessException internalError(String message, Throwable cause) {
        return new BusinessException(
                ErrorCode.INTERNAL_ERROR.getHttpStatus(),
                ErrorCode.INTERNAL_ERROR.getCode(),
                message,
                "internal_error",
                cause
        );
    }

    private static IErrorCode requireErrorCode(IErrorCode errorCode) {
        return Objects.requireNonNull(errorCode, "errorCode 不能为空");
    }

    private static String resolveMessage(IErrorCode errorCode, String message) {
        return (message != null && !message.isBlank()) ? message : errorCode.getMessage();
    }

    private static String resolveReason(IErrorCode errorCode, String reason) {
        if (reason != null && !reason.isBlank()) {
            return reason;
        }
        return normalizeReason(errorCode.getReason());
    }

    private static String normalizeReason(String reason) {
        return (reason != null && !reason.isBlank()) ? reason : null;
    }
}
