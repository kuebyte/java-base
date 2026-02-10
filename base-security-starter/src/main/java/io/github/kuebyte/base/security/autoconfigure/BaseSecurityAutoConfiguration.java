package io.github.kuebyte.base.security.autoconfigure;

import io.github.kuebyte.base.security.config.SecurityProperties;
import io.github.kuebyte.base.security.context.ContextPropagatingTaskDecorator;
import io.github.kuebyte.base.security.internal.InternalTokenValidator;
import io.github.kuebyte.base.security.jwt.JwtTokenProvider;
import io.github.kuebyte.base.security.jwt.JwtTokenVerifier;
import io.github.kuebyte.base.security.web.CurrentUserArgumentResolver;
import io.github.kuebyte.base.security.web.UserContextCleanupFilter;
import jakarta.servlet.Servlet;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionOutcome;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.autoconfigure.condition.SpringBootCondition;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.List;

/**
 * {@code base-security-starter} 自动装配入口：
 * <ul>
 *     <li>当配置了非空 {@code base.security.jwt.secret} 时自动注册 {@link JwtTokenProvider} 与 {@link JwtTokenVerifier}；</li>
 *     <li>注册 {@link InternalTokenValidator} 与 {@link ContextPropagatingTaskDecorator}；</li>
 *     <li>在 Servlet Web 环境下自动挂载 {@link CurrentUserArgumentResolver} 与 {@link UserContextCleanupFilter}。</li>
 * </ul>
 */
@AutoConfiguration
@EnableConfigurationProperties(SecurityProperties.class)
public class BaseSecurityAutoConfiguration {

    /**
     * 注册 HS256 JWT 签发器（仅在配置了非空密钥时生效，内部强制校验密钥不少于 32 字节）。
     */
    @Bean
    @Conditional(OnJwtSecretConfiguredCondition.class)
    @ConditionalOnMissingBean(JwtTokenProvider.class)
    public JwtTokenProvider jwtTokenProvider(SecurityProperties properties) {
        SecurityProperties.JwtProperties jwt = properties.getJwt();
        return new JwtTokenProvider(
                jwt.getSecret(),
                jwt.getIssuer(),
                jwt.getAccessTtl(),
                jwt.getRefreshTtl()
        );
    }

    /**
     * 注册 HS256 JWT 本地验签器（仅在配置了非空密钥时生效，内部强制校验密钥不少于 32 字节）。
     */
    @Bean
    @Conditional(OnJwtSecretConfiguredCondition.class)
    @ConditionalOnMissingBean(JwtTokenVerifier.class)
    public JwtTokenVerifier jwtTokenVerifier(SecurityProperties properties) {
        SecurityProperties.JwtProperties jwt = properties.getJwt();
        return new JwtTokenVerifier(
                jwt.getSecret(),
                jwt.getIssuer(),
                jwt.getClockSkewSeconds()
        );
    }

    /**
     * 注册统一内部服务令牌校验器（支持单一共享令牌、多服务独立凭证及自定义服务请求头名）。
     */
    @Bean
    @ConditionalOnMissingBean(InternalTokenValidator.class)
    public InternalTokenValidator internalTokenValidator(SecurityProperties properties) {
        return new InternalTokenValidator(
                properties.getInternalToken(),
                properties.getServiceCredentials(),
                properties.getServiceAliases(),
                properties.getServiceNameHeader(),
                properties.getServiceTokenHeader()
        );
    }

    /**
     * 注册跨异步/虚拟线程上下文透传装饰器（同时传播 UserContext 与 SLF4J MDC）。
     */
    @Bean
    @ConditionalOnMissingBean(ContextPropagatingTaskDecorator.class)
    public ContextPropagatingTaskDecorator contextPropagatingTaskDecorator() {
        return new ContextPropagatingTaskDecorator();
    }

    /**
     * Servlet Web 专属装配：注册 {@code @CurrentUser} 参数解析器与 {@code UserContextHolder} 兜底清理过滤器。
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    @ConditionalOnClass({Servlet.class, OncePerRequestFilter.class, WebMvcConfigurer.class})
    static class ServletSecurityWebConfiguration {

        @Bean
        @ConditionalOnMissingBean(CurrentUserArgumentResolver.class)
        public CurrentUserArgumentResolver currentUserArgumentResolver() {
            return new CurrentUserArgumentResolver();
        }

        @Bean
        public WebMvcConfigurer baseCurrentUserWebMvcConfigurer(
                CurrentUserArgumentResolver currentUserArgumentResolver
        ) {
            return new WebMvcConfigurer() {
                @Override
                public void addArgumentResolvers(List<HandlerMethodArgumentResolver> resolvers) {
                    resolvers.add(currentUserArgumentResolver);
                }
            };
        }

        @Bean
        @ConditionalOnMissingBean(name = "baseUserContextCleanupFilterRegistration")
        @ConditionalOnProperty(
                prefix = "base.security",
                name = "register-cleanup-filter",
                havingValue = "true",
                matchIfMissing = true
        )
        public FilterRegistrationBean<UserContextCleanupFilter> baseUserContextCleanupFilterRegistration() {
            FilterRegistrationBean<UserContextCleanupFilter> registration = new FilterRegistrationBean<>();
            registration.setFilter(new UserContextCleanupFilter());
            registration.setName("baseUserContextCleanupFilter");
            registration.addUrlPatterns("/*");
            // 紧随 TraceIdFilter 之后执行，确保整个请求链路结束后必清 ThreadLocal
            registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 20);
            return registration;
        }
    }

    /**
     * 检查 {@code base.security.jwt.secret} 是否配置为非空文本，避免空字符串触发密钥校验失败。
     */
    static final class OnJwtSecretConfiguredCondition extends SpringBootCondition {

        @Override
        public ConditionOutcome getMatchOutcome(ConditionContext context, AnnotatedTypeMetadata metadata) {
            String secret = context.getEnvironment().getProperty("base.security.jwt.secret");
            if (StringUtils.hasText(secret)) {
                return ConditionOutcome.match("已配置非空 base.security.jwt.secret");
            }
            return ConditionOutcome.noMatch("未配置非空 base.security.jwt.secret，跳过 JWT Bean 装配");
        }
    }
}
