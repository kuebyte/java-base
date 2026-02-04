package io.github.kuebyte.base.core.exception;

/**
 * 统一业务错误码契约接口。
 * <p>
 * 各业务微服务可定义领域专属错误码枚举实现本接口，统一交由 {@link BusinessException} 承载与全局异常处理器映射。
 */
public interface IErrorCode {

    /**
     * 获取业务状态码（0 表示成功，非 0 表示错误码）。
     */
    int getCode();

    /**
     * 获取默认人类可读错误提示信息。
     */
    String getMessage();

    /**
     * 获取建议返回的 HTTP 状态码（默认 200，协议类或资源类错误可覆写为 4xx/5xx）。
     */
    default int getHttpStatus() {
        return 200;
    }

    /**
     * 获取机器可读的错误原因标识（如 invalid_params、unauthorized），默认为空字符串。
     */
    default String getReason() {
        return "";
    }
}
