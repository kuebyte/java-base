package io.github.kuebyte.base.core.exception;

import io.github.kuebyte.base.core.response.ApiResponse;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.MessageSourceResolvable;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.BindException;
import org.springframework.validation.BindingResult;
import org.springframework.validation.FieldError;
import org.springframework.validation.ObjectError;
import org.springframework.validation.method.ParameterValidationResult;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 全局 Web 异常处理器，将业务异常、参数校验/绑定异常与兜底系统异常映射为标准 {@link ApiResponse} JSON。
 * <p>
 * 优先级设为 {@link Ordered#LOWEST_PRECEDENCE}，允许使用定制响应信封的微服务声明更高优先级 Advice 覆盖。
 */
@Slf4j
@RestControllerAdvice
@Order(Ordered.LOWEST_PRECEDENCE)
public class GlobalExceptionHandler {

    /**
     * 处理显式抛出的业务异常，按异常自带的 HTTP 状态码与业务码返回。
     */
    @ExceptionHandler(BusinessException.class)
    public ResponseEntity<ApiResponse<Void>> handleBusinessException(BusinessException ex) {
        HttpStatus status = HttpStatus.resolve(ex.getHttpStatus());
        if (status == null) {
            status = HttpStatus.INTERNAL_SERVER_ERROR;
        }
        if (status.is5xxServerError()) {
            log.error("捕获服务端业务异常: httpStatus={}, code={}, reason={}",
                    ex.getHttpStatus(), ex.getCode(), ex.getReason(), ex);
        }
        return ResponseEntity.status(status)
                .body(ApiResponse.error(ex.getCode(), ex.getMessage()));
    }

    /**
     * 处理 {@code @RequestBody @Valid} 请求体字段校验失败。
     */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiResponse<Void>> handleMethodArgumentNotValid(MethodArgumentNotValidException ex) {
        String msg = formatBindingResult(ex.getBindingResult());
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ApiResponse.error(ErrorCode.BAD_REQUEST.getCode(), msg));
    }

    /**
     * 处理 {@code @ModelAttribute} 或查询/表单参数数据绑定与校验失败。
     */
    @ExceptionHandler(BindException.class)
    public ResponseEntity<ApiResponse<Void>> handleBindException(BindException ex) {
        String msg = formatBindingResult(ex.getBindingResult());
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ApiResponse.error(ErrorCode.BAD_REQUEST.getCode(), msg));
    }

    /**
     * 处理 Spring 6.1+ / Boot 3.5 Controller 方法入参级联校验失败（如 {@code @RequestParam @Positive}）。
     */
    @ExceptionHandler(HandlerMethodValidationException.class)
    public ResponseEntity<ApiResponse<Void>> handleHandlerMethodValidation(HandlerMethodValidationException ex) {
        List<String> details = new ArrayList<>();
        for (ParameterValidationResult result : ex.getParameterValidationResults()) {
            String paramName = result.getMethodParameter().getParameterName();
            for (MessageSourceResolvable error : result.getResolvableErrors()) {
                String defaultMsg = error.getDefaultMessage() != null ? error.getDefaultMessage() : "参数非法";
                if (error instanceof FieldError fieldError) {
                    details.add(formatFieldError(fieldError));
                } else if (paramName != null && !paramName.isBlank()) {
                    details.add(paramName + ": " + defaultMsg);
                } else {
                    details.add(defaultMsg);
                }
            }
        }
        String msg = details.isEmpty() ? ErrorCode.BAD_REQUEST.getMessage() : String.join("; ", details);
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ApiResponse.error(ErrorCode.BAD_REQUEST.getCode(), msg));
    }

    /**
     * 处理 Jakarta Bean Validation {@link ConstraintViolationException}（常见于 {@code @Validated} 类级方法校验）。
     */
    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ApiResponse<Void>> handleConstraintViolation(ConstraintViolationException ex) {
        String detail = ex.getConstraintViolations().stream()
                .map(this::formatConstraintViolation)
                .collect(Collectors.joining("; "));
        String msg = detail.isEmpty() ? ErrorCode.BAD_REQUEST.getMessage() : detail;
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ApiResponse.error(ErrorCode.BAD_REQUEST.getCode(), msg));
    }

    /**
     * 处理请求体 JSON 语法错误、字段类型不匹配或请求体缺失。
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiResponse<Void>> handleHttpMessageNotReadable(HttpMessageNotReadableException ex) {
        log.debug("请求体 JSON 解析失败: {}", ex.getMessage());
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ApiResponse.error(ErrorCode.BAD_REQUEST.getCode(), "请求体 JSON 格式错误"));
    }

    /**
     * 处理缺少必填查询或表单请求参数。
     */
    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<ApiResponse<Void>> handleMissingServletRequestParameter(
            MissingServletRequestParameterException ex
    ) {
        String msg = "缺少必填请求参数: " + ex.getParameterName();
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ApiResponse.error(ErrorCode.BAD_REQUEST.getCode(), msg));
    }

    /**
     * 处理缺少必填 HTTP 请求头。
     */
    @ExceptionHandler(MissingRequestHeaderException.class)
    public ResponseEntity<ApiResponse<Void>> handleMissingRequestHeader(MissingRequestHeaderException ex) {
        String msg = "缺少必填请求头: " + ex.getHeaderName();
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ApiResponse.error(ErrorCode.BAD_REQUEST.getCode(), msg));
    }

    /**
     * 处理路径变量或查询参数类型转换失败。
     */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ApiResponse<Void>> handleMethodArgumentTypeMismatch(
            MethodArgumentTypeMismatchException ex
    ) {
        String paramName = ex.getName();
        String msg = (paramName != null && !paramName.isBlank())
                ? "请求参数类型无效: " + paramName
                : "请求参数类型无效";
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ApiResponse.error(ErrorCode.BAD_REQUEST.getCode(), msg));
    }

    /**
     * 处理未找到路由资源。
     */
    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ApiResponse<Void>> handleNoResourceFound(NoResourceFoundException ex) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(ApiResponse.error(ErrorCode.NOT_FOUND));
    }

    /**
     * 处理不支持的 HTTP 请求方法。
     */
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ApiResponse<Void>> handleMethodNotSupported(HttpRequestMethodNotSupportedException ex) {
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED)
                .body(ApiResponse.error(HttpStatus.METHOD_NOT_ALLOWED.value(), "不支持的请求方法"));
    }

    /**
     * 处理非法参数运行时异常。
     */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ApiResponse<Void>> handleIllegalArgument(IllegalArgumentException ex) {
        String msg = (ex.getMessage() != null && !ex.getMessage().isBlank())
                ? ex.getMessage()
                : ErrorCode.BAD_REQUEST.getMessage();
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ApiResponse.error(ErrorCode.BAD_REQUEST.getCode(), msg));
    }

    /**
     * 兜底处理未预期内部异常，记录完整服务端堆栈并避免向外部暴露敏感细节。
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<Void>> handleUnexpectedException(Exception ex) {
        log.error("捕获未预期服务端异常", ex);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(ApiResponse.error(ErrorCode.INTERNAL_ERROR));
    }

    private String formatBindingResult(BindingResult bindingResult) {
        if (bindingResult == null) {
            return ErrorCode.BAD_REQUEST.getMessage();
        }
        List<String> errors = new ArrayList<>();
        for (FieldError fieldError : bindingResult.getFieldErrors()) {
            errors.add(formatFieldError(fieldError));
        }
        for (ObjectError globalError : bindingResult.getGlobalErrors()) {
            String defaultMsg = globalError.getDefaultMessage() != null ? globalError.getDefaultMessage() : "参数非法";
            errors.add(globalError.getObjectName() + ": " + defaultMsg);
        }
        return errors.isEmpty() ? ErrorCode.BAD_REQUEST.getMessage() : String.join("; ", errors);
    }

    private String formatFieldError(FieldError fe) {
        String defaultMsg = fe.getDefaultMessage() != null ? fe.getDefaultMessage() : "参数非法";
        return fe.getField() + ": " + defaultMsg;
    }

    private String formatConstraintViolation(ConstraintViolation<?> violation) {
        String path = violation.getPropertyPath() != null ? violation.getPropertyPath().toString() : "";
        String message = violation.getMessage() != null ? violation.getMessage() : "参数非法";
        return path.isBlank() ? message : path + ": " + message;
    }
}
