package io.github.kuebyte.base.core.exception;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * 通用业务与协议错误码枚举，实现 {@link IErrorCode} 契约并覆盖常见 HTTP 与微服务业务状态码语义。
 */
@Getter
@RequiredArgsConstructor
public enum ErrorCode implements IErrorCode {

    /**
     * 请求成功
     */
    OK(0, 200, "ok", ""),

    /**
     * 请求参数不合法
     */
    BAD_REQUEST(400, 400, "请求参数无效", "invalid_params"),

    /**
     * 未登录或认证凭证无效
     */
    UNAUTHORIZED(401, 401, "未授权或凭证无效", "unauthorized"),

    /**
     * 无访问权限或账号受限
     */
    FORBIDDEN(403, 403, "无权访问", "forbidden"),

    /**
     * 目标资源不存在
     */
    NOT_FOUND(404, 404, "资源不存在", "not_found"),

    /**
     * 业务状态或唯一约束冲突
     */
    CONFLICT(409, 409, "资源冲突", "conflict"),

    /**
     * 触发频率限制
     */
    TOO_MANY_REQUESTS(429, 429, "请求过于频繁，请稍后重试", "rate_limited"),

    /**
     * 服务内部未预期异常
     */
    INTERNAL_ERROR(500, 500, "服务内部异常", "internal_error"),

    /**
     * 下游依赖暂不可用
     */
    SERVICE_UNAVAILABLE(503, 503, "下游服务暂不可用", "service_unavailable");

    private final int code;
    private final int httpStatus;
    private final String message;
    private final String reason;
}
