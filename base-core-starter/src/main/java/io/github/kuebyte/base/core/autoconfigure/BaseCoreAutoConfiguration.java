package io.github.kuebyte.base.core.autoconfigure;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.github.kuebyte.base.core.exception.GlobalExceptionHandler;
import io.github.kuebyte.base.core.trace.MicrometerTraceSpanSupplier;
import io.github.kuebyte.base.core.trace.TraceIdFilter;
import io.github.kuebyte.base.core.trace.TraceSpanSupplier;
import io.micrometer.tracing.Tracer;
import jakarta.servlet.Servlet;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.autoconfigure.jackson.Jackson2ObjectMapperBuilderCustomizer;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * {@code base-core-starter} 自动装配配置：统一 Jackson 日期与未知字段策略，以及 Servlet Web 链路过滤器和全局异常处理。
 */
@AutoConfiguration
public class BaseCoreAutoConfiguration {

    /**
     * 统一配置 Spring Boot 默认 ObjectMapper：启用 JavaTimeModule、禁用日期写时间戳、忽略未知字段。
     */
    @Bean
    @ConditionalOnClass(Jackson2ObjectMapperBuilderCustomizer.class)
    public Jackson2ObjectMapperBuilderCustomizer baseJacksonCustomizer() {
        return builder -> builder
                .modulesToInstall(JavaTimeModule.class)
                .featuresToDisable(
                        SerializationFeature.WRITE_DATES_AS_TIMESTAMPS,
                        DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES
                );
    }

    /**
     * Servlet Web 环境专属自动装配，非 Web 模块不会触发类加载。
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    @ConditionalOnClass({Servlet.class, OncePerRequestFilter.class})
    static class ServletWebCoreConfiguration {

        /**
         * 仅在类路径存在 Micrometer Tracing 时注册活动 Span 读取桥接器，避免无 Tracing 依赖的服务触发类加载异常。
         */
        @Configuration(proxyBeanMethods = false)
        @ConditionalOnClass(name = "io.micrometer.tracing.Tracer")
        static class MicrometerTracingBridgeConfiguration {

            @Bean
            @ConditionalOnMissingBean(TraceSpanSupplier.class)
            public TraceSpanSupplier micrometerTraceSpanSupplier(ObjectProvider<Tracer> tracerProvider) {
                return new MicrometerTraceSpanSupplier(tracerProvider);
            }
        }

        /**
         * 注册链路追踪过滤器，优先级紧随最外层观测过滤器之后，以便读取已激活的 Micrometer Span 并回写响应头。
         */
        @Bean
        @ConditionalOnMissingBean(name = "baseTraceIdFilterRegistration")
        public FilterRegistrationBean<TraceIdFilter> baseTraceIdFilterRegistration(
                ObjectProvider<TraceSpanSupplier> spanSupplierProvider
        ) {
            FilterRegistrationBean<TraceIdFilter> registration = new FilterRegistrationBean<>();
            registration.setFilter(new TraceIdFilter(spanSupplierProvider.getIfAvailable()));
            registration.setName("baseTraceIdFilter");
            registration.addUrlPatterns("/*");
            registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 10);
            return registration;
        }

        /**
         * 注册默认全局异常处理器（允许通过配置项关闭以便网关等应用定制异常信封）。
         */
        @Bean
        @ConditionalOnClass(RestControllerAdvice.class)
        @ConditionalOnMissingBean(GlobalExceptionHandler.class)
        @ConditionalOnProperty(
                prefix = "base.core.global-exception-handler",
                name = "enabled",
                havingValue = "true",
                matchIfMissing = true
        )
        public GlobalExceptionHandler baseGlobalExceptionHandler() {
            return new GlobalExceptionHandler();
        }
    }
}
