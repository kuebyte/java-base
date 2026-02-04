package io.github.kuebyte.base.core.response;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.github.kuebyte.base.core.exception.ErrorCode;
import io.github.kuebyte.base.core.exception.IErrorCode;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 通用业务接口统一响应信封（成功时 code=0）。
 *
 * @param <T> 响应载荷类型
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ApiResponse<T> {

    /**
     * 业务状态码（0 表示成功，非 0 表示错误码）
     */
    private int code;

    /**
     * 人类可读的响应提示信息
     */
    private String message;

    /**
     * 响应业务数据（为空时默认省略）
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private T data;

    /**
     * 构造无数据的成功响应。
     */
    public static <T> ApiResponse<T> ok() {
        return new ApiResponse<>(ErrorCode.OK.getCode(), ErrorCode.OK.getMessage(), null);
    }

    /**
     * 构造携带业务数据的成功响应。
     */
    public static <T> ApiResponse<T> ok(T data) {
        return new ApiResponse<>(ErrorCode.OK.getCode(), ErrorCode.OK.getMessage(), data);
    }

    /**
     * 构造指定错误码与错误消息的失败响应。
     */
    public static <T> ApiResponse<T> error(int code, String message) {
        return new ApiResponse<>(code, message, null);
    }

    /**
     * 基于预定义错误码枚举构造失败响应。
     */
    public static <T> ApiResponse<T> error(ErrorCode errorCode) {
        return error((IErrorCode) errorCode);
    }

    /**
     * 基于预定义错误码枚举与自定义消息构造失败响应。
     */
    public static <T> ApiResponse<T> error(ErrorCode errorCode, String message) {
        return error((IErrorCode) errorCode, message);
    }

    /**
     * 基于统一错误码契约构造失败响应。
     */
    public static <T> ApiResponse<T> error(IErrorCode errorCode) {
        return new ApiResponse<>(errorCode.getCode(), errorCode.getMessage(), null);
    }

    /**
     * 基于统一错误码契约与自定义消息构造失败响应。
     */
    public static <T> ApiResponse<T> error(IErrorCode errorCode, String message) {
        String resolved = (message != null && !message.isBlank()) ? message : errorCode.getMessage();
        return new ApiResponse<>(errorCode.getCode(), resolved, null);
    }

    /**
     * 判断当前响应是否为业务成功（不输出到 JSON 字段中）。
     */
    @JsonIgnore
    public boolean isSuccess() {
        return this.code == ErrorCode.OK.getCode();
    }
}
