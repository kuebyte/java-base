package io.github.kuebyte.base.core.trace;

import io.github.kuebyte.base.core.autoconfigure.BaseCoreAutoConfiguration;
import io.github.kuebyte.base.core.exception.GlobalExceptionHandler;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 测试 TraceIdFilter 对 Micrometer Tracing、W3C traceparent、X-Trace-Id 解析、MDC 清理及自动装配降级行为。
 */
class TraceIdFilterTest {

    @Test
    void shouldExtractTraceparentAndCleanMdc() throws Exception {
        TraceIdFilter filter = new TraceIdFilter();
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader(TraceConstants.HEADER_TRACEPARENT, "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01");
        MockHttpServletResponse resp = new MockHttpServletResponse();

        AtomicReference<String> seenTrace = new AtomicReference<>();
        AtomicReference<String> seenSpan = new AtomicReference<>();
        FilterChain chain = (r, s) -> {
            seenTrace.set(TraceContext.currentTraceId());
            seenSpan.set(TraceContext.currentSpanId());
            assertThat(TraceContext.currentTraceIdOpt()).contains("4bf92f3577b34da6a3ce929d0e0e4736");
            assertThat(TraceContext.currentSpanIdOpt()).contains("00f067aa0ba902b7");
            assertThat(TraceContext.currentRequestIdOpt()).contains("4bf92f3577b34da6a3ce929d0e0e4736");
        };

        filter.doFilter(req, resp, chain);

        assertThat(seenTrace.get()).isEqualTo("4bf92f3577b34da6a3ce929d0e0e4736");
        assertThat(seenSpan.get()).isEqualTo("00f067aa0ba902b7");
        assertThat(resp.getHeader(TraceConstants.HEADER_X_TRACE_ID)).isEqualTo("4bf92f3577b34da6a3ce929d0e0e4736");
        // 过滤器结束后必须清理 MDC，防止线程复用串号
        assertThat(MDC.get(TraceConstants.MDC_TRACE_ID)).isNull();
        assertThat(MDC.get(TraceConstants.MDC_SPAN_ID)).isNull();
    }

    @Test
    void shouldPreferExplicitXTraceIdAndGenerateWhenMissing() throws Exception {
        TraceIdFilter filter = new TraceIdFilter();

        MockHttpServletRequest req1 = new MockHttpServletRequest();
        req1.addHeader(TraceConstants.HEADER_X_TRACE_ID, "custom-trace-001");
        req1.addHeader(TraceConstants.HEADER_X_REQUEST_ID, "custom-req-001");
        MockHttpServletResponse resp1 = new MockHttpServletResponse();
        filter.doFilter(req1, resp1, (r, s) -> {
            assertThat(TraceContext.currentTraceId()).isEqualTo("custom-trace-001");
            assertThat(TraceContext.currentRequestId()).isEqualTo("custom-req-001");
        });
        assertThat(resp1.getHeader(TraceConstants.HEADER_X_TRACE_ID)).isEqualTo("custom-trace-001");
        assertThat(resp1.getHeader(TraceConstants.HEADER_X_REQUEST_ID)).isEqualTo("custom-req-001");

        MockHttpServletRequest req2 = new MockHttpServletRequest();
        MockHttpServletResponse resp2 = new MockHttpServletResponse();
        filter.doFilter(req2, resp2, (r, s) -> assertThat(TraceContext.currentTraceId()).hasSize(32));
        assertThat(resp2.getHeader(TraceConstants.HEADER_X_TRACE_ID)).hasSize(32);
    }

    @Test
    void shouldPreferMicrometerTracerActiveSpanAndFallbackWhenNoopOrAbsent() throws Exception {
        Tracer tracer = mock(Tracer.class);
        Span span = mock(Span.class);
        io.micrometer.tracing.TraceContext micrometerCtx = mock(io.micrometer.tracing.TraceContext.class);
        when(tracer.currentSpan()).thenReturn(span);
        when(span.context()).thenReturn(micrometerCtx);
        when(micrometerCtx.traceId()).thenReturn("1234567890abcdef1234567890abcdef");
        when(micrometerCtx.spanId()).thenReturn("abcdef1234567890");

        TraceIdFilter filter = new TraceIdFilter(new MicrometerTraceSpanSupplier(tracer));
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader(TraceConstants.HEADER_X_TRACE_ID, "header-trace-ignored");
        req.addHeader(TraceConstants.HEADER_X_REQUEST_ID, "explicit-req-99");
        MockHttpServletResponse resp = new MockHttpServletResponse();

        filter.doFilter(req, resp, (r, s) -> {
            assertThat(TraceContext.currentTraceId()).isEqualTo("1234567890abcdef1234567890abcdef");
            assertThat(TraceContext.currentSpanId()).isEqualTo("abcdef1234567890");
            assertThat(TraceContext.currentRequestId()).isEqualTo("explicit-req-99");
        });
        assertThat(resp.getHeader(TraceConstants.HEADER_X_TRACE_ID)).isEqualTo("1234567890abcdef1234567890abcdef");
        assertThat(resp.getHeader(TraceConstants.HEADER_X_REQUEST_ID)).isEqualTo("explicit-req-99");

        // 全 0 无效 Span 时必须平滑回退到 TraceContext 生成或请求头解析
        when(micrometerCtx.traceId()).thenReturn("00000000000000000000000000000000");
        MockHttpServletRequest fallbackReq = new MockHttpServletRequest();
        MockHttpServletResponse fallbackResp = new MockHttpServletResponse();
        filter.doFilter(fallbackReq, fallbackResp, (r, s) -> assertThat(TraceContext.currentTraceId()).hasSize(32));
        assertThat(fallbackResp.getHeader(TraceConstants.HEADER_X_TRACE_ID)).hasSize(32);
        assertThat(fallbackResp.getHeader(TraceConstants.HEADER_X_REQUEST_ID))
                .isEqualTo(fallbackResp.getHeader(TraceConstants.HEADER_X_TRACE_ID));
    }

    @Test
    @SuppressWarnings("unchecked")
    void autoConfigurationShouldWireMicrometerBridgeWhenPresentAndGracefullyFallbackWhenAbsent() {
        Tracer tracer = mock(Tracer.class);
        Span span = mock(Span.class);
        io.micrometer.tracing.TraceContext micrometerCtx = mock(io.micrometer.tracing.TraceContext.class);
        when(tracer.currentSpan()).thenReturn(span);
        when(span.context()).thenReturn(micrometerCtx);
        when(micrometerCtx.traceId()).thenReturn("aaaa567890abcdef1234567890abcdef");
        when(micrometerCtx.spanId()).thenReturn("bbbbef1234567890");

        // 1. 容器存在 Micrometer Tracer 时自动桥接
        new WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(BaseCoreAutoConfiguration.class))
                .withBean(Tracer.class, () -> tracer)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(TraceSpanSupplier.class);
                    assertThat(context).hasSingleBean(GlobalExceptionHandler.class);
                    FilterRegistrationBean<TraceIdFilter> reg = context.getBean(
                            "baseTraceIdFilterRegistration", FilterRegistrationBean.class);
                    MockHttpServletResponse resp = new MockHttpServletResponse();
                    reg.getFilter().doFilter(new MockHttpServletRequest(), resp, (r, s) -> {
                    });
                    assertThat(resp.getHeader(TraceConstants.HEADER_X_TRACE_ID))
                            .isEqualTo("aaaa567890abcdef1234567890abcdef");
                });

        // 2. 类路径完全不存在 Micrometer Tracing 时平滑回退且不报 NoClassDefFoundError，且支持按配置关闭全局异常处理
        new WebApplicationContextRunner()
                .withClassLoader(new FilteredClassLoader("io.micrometer.tracing"))
                .withConfiguration(AutoConfigurations.of(BaseCoreAutoConfiguration.class))
                .withPropertyValues("base.core.global-exception-handler.enabled=false")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(TraceSpanSupplier.class);
                    assertThat(context).doesNotHaveBean(GlobalExceptionHandler.class);
                    FilterRegistrationBean<TraceIdFilter> reg = context.getBean(
                            "baseTraceIdFilterRegistration", FilterRegistrationBean.class);
                    MockHttpServletResponse resp = new MockHttpServletResponse();
                    reg.getFilter().doFilter(new MockHttpServletRequest(), resp, (r, s) -> {
                    });
                    assertThat(resp.getHeader(TraceConstants.HEADER_X_TRACE_ID)).hasSize(32);
                });
    }
}
