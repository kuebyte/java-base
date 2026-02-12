package io.github.kuebyte.base.feign.exception;

import io.github.kuebyte.base.core.exception.BusinessException;
import lombok.Getter;

/**
 * OpenFeign 下游调用失败异常，继承 {@link BusinessException}，
 * 在保持统一业务异常语义的同时保留下游方法标识与原始 HTTP 状态码供调用方按需降级或分类处理。
 */
@Getter
public class FeignDownstreamException extends BusinessException {

    /**
     * Feign 客户端方法标识（如 {@code UserFeignClient#getUserById(Long)}）
     */
    private final String methodKey;

    /**
     * 下游服务返回的原始 HTTP 状态码
     */
    private final int downstreamStatus;

    public FeignDownstreamException(
            String methodKey,
            int downstreamStatus,
            int httpStatus,
            int code,
            String message,
            String reason
    ) {
        this(methodKey, downstreamStatus, httpStatus, code, message, reason, null);
    }

    public FeignDownstreamException(
            String methodKey,
            int downstreamStatus,
            int httpStatus,
            int code,
            String message,
            String reason,
            Throwable cause
    ) {
        super(httpStatus, code, message, reason, cause);
        this.methodKey = methodKey;
        this.downstreamStatus = downstreamStatus;
    }

    /**
     * 下游是否返回 4xx 客户端错误。
     */
    public boolean isClientError() {
        return downstreamStatus >= 400 && downstreamStatus < 500;
    }

    /**
     * 下游是否返回 5xx 服务端错误。
     */
    public boolean isServerError() {
        return downstreamStatus >= 500;
    }

    /**
     * 下游是否返回 404 资源不存在。
     */
    public boolean isNotFound() {
        return downstreamStatus == 404;
    }
}
