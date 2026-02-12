package io.github.kuebyte.base.feign.interceptor;

import feign.RequestTemplate;
import io.github.kuebyte.base.core.trace.TraceConstants;
import io.github.kuebyte.base.feign.config.FeignCommonProperties;
import io.github.kuebyte.base.security.config.SecurityProperties;
import io.github.kuebyte.base.security.context.UserContext;
import io.github.kuebyte.base.security.context.UserContextHolder;
import io.github.kuebyte.base.security.internal.SecurityHeaders;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * OpenFeign 统一链路与鉴权请求拦截器单元测试。
 */
class FeignTraceAndAuthRequestInterceptorTest {

    @AfterEach
    void tearDown() {
        UserContextHolder.clear();
        RequestContextHolder.resetRequestAttributes();
        MDC.clear();
    }

    @Test
    void shouldPropagateTraceUserContextAndInternalTokenWithoutOverwritingExplicitHeaders() {
        MDC.put(TraceConstants.MDC_TRACE_ID, "0123456789abcdef0123456789abcdef");
        MDC.put(TraceConstants.MDC_SPAN_ID, "0123456789abcdef");
        MDC.put(TraceConstants.MDC_REQUEST_ID, "req-1001");

        UserContextHolder.set(UserContext.builder()
                .userId(12345L)
                .spaceId(678L)
                .token("jwt-abc")
                .authenticated(true)
                .build());

        FeignCommonProperties props = new FeignCommonProperties();
        props.setInternalToken("internal-secret");
        props.setServiceName("api-gateway");
        props.setServiceToken("gw-service-token");

        FeignTraceAndAuthRequestInterceptor interceptor = new FeignTraceAndAuthRequestInterceptor(props);

        // 1. 常规请求自动补齐全部透传头与内部凭证头
        RequestTemplate template = new RequestTemplate();
        interceptor.apply(template);

        assertThat(template.headers().get(TraceConstants.HEADER_X_TRACE_ID))
                .containsExactly("0123456789abcdef0123456789abcdef");
        assertThat(template.headers().get(TraceConstants.HEADER_X_REQUEST_ID))
                .containsExactly("req-1001");
        assertThat(template.headers().get(TraceConstants.HEADER_TRACEPARENT))
                .containsExactly("00-0123456789abcdef0123456789abcdef-0123456789abcdef-01");
        assertThat(template.headers().get(SecurityHeaders.HEADER_AUTHORIZATION))
                .containsExactly("Bearer jwt-abc");
        assertThat(template.headers().get(SecurityHeaders.HEADER_SPACE_ID))
                .containsExactly("678");
        assertThat(template.headers().get(SecurityHeaders.HEADER_USER_ID))
                .containsExactly("12345");
        assertThat(template.headers().get(SecurityHeaders.HEADER_INTERNAL_TOKEN))
                .containsExactly("internal-secret");
        assertThat(template.headers().get(SecurityHeaders.HEADER_SERVICE_NAME))
                .containsExactly("api-gateway");
        assertThat(template.headers().get(SecurityHeaders.HEADER_SERVICE_TOKEN))
                .containsExactly("gw-service-token");

        // 2. 接口方法显式传入同名请求头时严禁被拦截器覆盖（忽略大小写）
        RequestTemplate explicitTemplate = new RequestTemplate();
        explicitTemplate.header("authorization", "Bearer explicit-override-token");
        explicitTemplate.header("X-Space-Id", "999");
        explicitTemplate.header("X-Internal-Token", "explicit-internal");

        interceptor.apply(explicitTemplate);

        assertThat(explicitTemplate.headers().get("authorization"))
                .containsExactly("Bearer explicit-override-token");
        assertThat(explicitTemplate.headers().get(SecurityHeaders.HEADER_AUTHORIZATION))
                .containsExactly("Bearer explicit-override-token");
        assertThat(explicitTemplate.headers().get(SecurityHeaders.HEADER_SPACE_ID))
                .containsExactly("999");
        assertThat(explicitTemplate.headers().get(SecurityHeaders.HEADER_INTERNAL_TOKEN))
                .containsExactly("explicit-internal");
    }

    @Test
    void shouldFallbackToServletRequestAndSecurityPropertiesIncludingCustomServiceHeaders() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader(SecurityHeaders.HEADER_AUTHORIZATION, "Bearer from-servlet");
        request.addHeader(SecurityHeaders.HEADER_SPACE_ID, "501");
        request.addHeader(TraceConstants.HEADER_X_TRACE_ID, "fedcba9876543210fedcba9876543210");
        request.addHeader(TraceConstants.HEADER_TRACEPARENT, "00-fedcba9876543210fedcba9876543210-1122334455667788-01");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));

        FeignCommonProperties feignProps = new FeignCommonProperties();
        feignProps.setServiceName("edge-gateway");
        SecurityProperties securityProps = new SecurityProperties();
        securityProps.setInternalToken("fallback-security-token");
        securityProps.setServiceNameHeader("X-Custom-Service-Name");
        securityProps.setServiceTokenHeader("X-Custom-Service-Token");

        FeignTraceAndAuthRequestInterceptor interceptor =
                new FeignTraceAndAuthRequestInterceptor(feignProps, securityProps);
        RequestTemplate template = new RequestTemplate();
        interceptor.apply(template);

        assertThat(template.headers().get(SecurityHeaders.HEADER_AUTHORIZATION))
                .containsExactly("Bearer from-servlet");
        assertThat(template.headers().get(SecurityHeaders.HEADER_SPACE_ID))
                .containsExactly("501");
        assertThat(template.headers().get(TraceConstants.HEADER_X_TRACE_ID))
                .containsExactly("fedcba9876543210fedcba9876543210");
        assertThat(template.headers().get(TraceConstants.HEADER_X_REQUEST_ID))
                .containsExactly("fedcba9876543210fedcba9876543210");
        assertThat(template.headers().get(TraceConstants.HEADER_TRACEPARENT))
                .containsExactly("00-fedcba9876543210fedcba9876543210-1122334455667788-01");
        assertThat(template.headers().get(SecurityHeaders.HEADER_INTERNAL_TOKEN))
                .containsExactly("fallback-security-token");
        assertThat(template.headers().get("X-Custom-Service-Name"))
                .containsExactly("edge-gateway");
        assertThat(template.headers().get("X-Custom-Service-Token"))
                .containsExactly("fallback-security-token");
    }

    @Test
    void shouldRespectPropagationFeatureToggles() {
        UserContextHolder.set(UserContext.builder()
                .userId(1L)
                .spaceId(2L)
                .token("secret-token")
                .authenticated(true)
                .build());
        MDC.put(TraceConstants.MDC_TRACE_ID, "trace-disabled");

        FeignCommonProperties props = new FeignCommonProperties();
        props.setPropagateAuthorization(false);
        props.setPropagateSpaceId(false);
        props.setPropagateUserId(false);
        props.setPropagateTraceHeaders(false);

        FeignTraceAndAuthRequestInterceptor interceptor = new FeignTraceAndAuthRequestInterceptor(props);
        RequestTemplate template = new RequestTemplate();
        interceptor.apply(template);

        assertThat(template.headers()).isEmpty();
    }
}
