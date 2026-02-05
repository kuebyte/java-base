package io.github.kuebyte.base.core.exception;

import io.github.kuebyte.base.core.response.ApiResponse;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Valid;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.Data;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 验证 {@link IErrorCode}、{@link BusinessException} 重载及 {@link GlobalExceptionHandler} 全量参数校验异常处理。
 */
class GlobalExceptionHandlerTest {

    private MockMvc mockMvc;
    private GlobalExceptionHandler handler;

    enum CustomBizErrorCode implements IErrorCode {
        RESOURCE_LOCKED(10042, "资源已锁定", 409, "resource_locked"),
        DEFAULT_STATUS_CODE(10001, "默认状态码错误", 0, "");

        private final int code;
        private final String message;
        private final int httpStatus;
        private final String reason;

        CustomBizErrorCode(int code, String message, int httpStatus, String reason) {
            this.code = code;
            this.message = message;
            this.httpStatus = httpStatus;
            this.reason = reason;
        }

        @Override
        public int getCode() {
            return code;
        }

        @Override
        public String getMessage() {
            return message;
        }

        @Override
        public int getHttpStatus() {
            return httpStatus > 0 ? httpStatus : IErrorCode.super.getHttpStatus();
        }

        @Override
        public String getReason() {
            return reason;
        }
    }

    @Data
    static class CreateReq {
        @NotBlank(message = "标题不能为空")
        private String title;

        @NotNull(message = "分类 ID 不能为空")
        @Min(value = 1, message = "分类 ID 必须大于 0")
        private Long categoryId;
    }

    @Data
    static class PageQuery {
        @Min(value = 1, message = "页码必须大于等于 1")
        private int page = 1;
    }

    @RestController
    static class SampleController {

        @PostMapping("/test/body")
        ApiResponse<String> body(@RequestBody @Valid CreateReq req) {
            return ApiResponse.ok(req.getTitle());
        }

        @GetMapping("/test/query-model")
        ApiResponse<Integer> queryModel(@ModelAttribute @Valid PageQuery query) {
            return ApiResponse.ok(query.getPage());
        }

        @GetMapping("/test/required-param")
        ApiResponse<String> requiredParam(@RequestParam("scene") String scene) {
            return ApiResponse.ok(scene);
        }

        @GetMapping("/test/required-header")
        ApiResponse<String> requiredHeader(@RequestHeader("X-Space-Id") Long spaceId) {
            return ApiResponse.ok(String.valueOf(spaceId));
        }

        @GetMapping("/test/path/{id}")
        ApiResponse<Long> pathId(@PathVariable("id") Long id) {
            return ApiResponse.ok(id);
        }

        @GetMapping("/test/method-validation")
        ApiResponse<Integer> methodValidation(@RequestParam("limit") @Min(value = 1, message = "limit 至少为 1") int limit) {
            return ApiResponse.ok(limit);
        }

        @GetMapping("/test/biz-error")
        ApiResponse<Void> bizError() {
            throw new BusinessException(CustomBizErrorCode.RESOURCE_LOCKED);
        }

        @GetMapping("/test/constraint-error")
        ApiResponse<Void> constraintError() {
            Validator validator = Validation.buildDefaultValidatorFactory().getValidator();
            CreateReq invalid = new CreateReq();
            invalid.setTitle("");
            invalid.setCategoryId(0L);
            Set<ConstraintViolation<CreateReq>> violations = validator.validate(invalid);
            throw new ConstraintViolationException(violations);
        }

        @GetMapping("/test/unexpected-error")
        ApiResponse<Void> unexpectedError() {
            throw new RuntimeException("sensitive db error");
        }
    }

    @BeforeEach
    void setUp() {
        handler = new GlobalExceptionHandler();
        LocalValidatorFactoryBean validator = new LocalValidatorFactoryBean();
        validator.afterPropertiesSet();
        mockMvc = MockMvcBuilders.standaloneSetup(new SampleController())
                .setControllerAdvice(handler)
                .setValidator(validator)
                .build();
    }

    @Test
    void shouldSupportIErrorCodeAndBackwardCompatibleBusinessExceptionConstructors() {
        assertThat(ErrorCode.BAD_REQUEST).isInstanceOf(IErrorCode.class);
        assertThat(ErrorCode.BAD_REQUEST.getReason()).isEqualTo("invalid_params");
        assertThat(CustomBizErrorCode.DEFAULT_STATUS_CODE.getHttpStatus()).isEqualTo(200);
        assertThat(CustomBizErrorCode.DEFAULT_STATUS_CODE.getReason()).isEmpty();

        BusinessException fromCustom = new BusinessException(CustomBizErrorCode.RESOURCE_LOCKED);
        assertThat(fromCustom.getHttpStatus()).isEqualTo(409);
        assertThat(fromCustom.getCode()).isEqualTo(10042);
        assertThat(fromCustom.getMessage()).isEqualTo("资源已锁定");
        assertThat(fromCustom.getReason()).isEqualTo("resource_locked");
        assertThat(fromCustom.getErrorCode()).isSameAs(CustomBizErrorCode.RESOURCE_LOCKED);

        BusinessException overrideHttpStatus = new BusinessException(
                CustomBizErrorCode.RESOURCE_LOCKED, 423, "当前不可编辑", "locked_by_admin");
        assertThat(overrideHttpStatus.getHttpStatus()).isEqualTo(423);
        assertThat(overrideHttpStatus.getCode()).isEqualTo(10042);
        assertThat(overrideHttpStatus.getMessage()).isEqualTo("当前不可编辑");
        assertThat(overrideHttpStatus.getReason()).isEqualTo("locked_by_admin");

        BusinessException rateLimited = BusinessException.tooManyRequests("触发限流", 2500L);
        assertThat(rateLimited.getHttpStatus()).isEqualTo(429);
        assertThat(rateLimited.getRetryAfterMs()).isEqualTo(2500L);

        ApiResponse<Void> apiError = ApiResponse.error(CustomBizErrorCode.RESOURCE_LOCKED);
        assertThat(apiError.getCode()).isEqualTo(10042);
        assertThat(apiError.getMessage()).isEqualTo("资源已锁定");
        assertThat(apiError.isSuccess()).isFalse();
    }

    @Test
    void shouldHandleValidationBindingAndParameterExceptionsConsistently() throws Exception {
        // 1. MethodArgumentNotValidException (@RequestBody @Valid)
        mockMvc.perform(post("/test/body")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"\",\"categoryId\":0}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message", containsString("title: 标题不能为空")))
                .andExpect(jsonPath("$.message", containsString("categoryId: 分类 ID 必须大于 0")));

        // 2. BindException (@ModelAttribute @Valid)
        mockMvc.perform(get("/test/query-model").param("page", "0"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message", containsString("page: 页码必须大于等于 1")));

        // 3. ConstraintViolationException
        mockMvc.perform(get("/test/constraint-error"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message", containsString("标题不能为空")));

        // 4. HandlerMethodValidationException (Spring Boot 3.5 方法级校验)
        mockMvc.perform(get("/test/method-validation").param("limit", "0"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message", containsString("limit 至少为 1")));

        // 5. MissingServletRequestParameterException
        mockMvc.perform(get("/test/required-param"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message", containsString("scene")));

        // 6. MissingRequestHeaderException
        mockMvc.perform(get("/test/required-header"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message", containsString("X-Space-Id")));

        // 7. MethodArgumentTypeMismatchException
        mockMvc.perform(get("/test/path/not-a-number"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message", containsString("id")));

        // 8. HttpMessageNotReadableException
        mockMvc.perform(post("/test/body")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{invalid-json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value("请求体 JSON 格式错误"));
    }

    @Test
    void shouldHandleCustomBusinessExceptionAndHideUnexpectedErrorDetails() throws Exception {
        mockMvc.perform(get("/test/biz-error"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(10042))
                .andExpect(jsonPath("$.message").value("资源已锁定"));

        mockMvc.perform(get("/test/unexpected-error"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value(500))
                .andExpect(jsonPath("$.message").value(ErrorCode.INTERNAL_ERROR.getMessage()));

        ResponseEntity<ApiResponse<Void>> fallbackStatus = handler.handleBusinessException(
                new BusinessException(999, 5001, "未知 HTTP 状态码"));
        assertThat(fallbackStatus.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
    }
}
