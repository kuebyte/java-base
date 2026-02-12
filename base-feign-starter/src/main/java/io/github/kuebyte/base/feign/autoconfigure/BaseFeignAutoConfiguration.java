package io.github.kuebyte.base.feign.autoconfigure;

import com.fasterxml.jackson.databind.ObjectMapper;
import feign.Feign;
import feign.RequestInterceptor;
import feign.codec.ErrorDecoder;
import io.github.kuebyte.base.feign.codec.ApiResponseErrorDecoder;
import io.github.kuebyte.base.feign.config.FeignCommonProperties;
import io.github.kuebyte.base.feign.interceptor.FeignTraceAndAuthRequestInterceptor;
import io.github.kuebyte.base.security.config.SecurityProperties;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.SchemePortResolver;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.impl.DefaultSchemePortResolver;
import org.apache.hc.client5.http.impl.classic.HttpClientBuilder;
import org.apache.hc.client5.http.impl.io.DefaultHttpClientConnectionOperator;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.impl.routing.DefaultRoutePlanner;
import org.apache.hc.client5.http.io.HttpClientConnectionManager;
import org.apache.hc.client5.http.io.HttpClientConnectionOperator;
import org.apache.hc.client5.http.ssl.DefaultClientTlsStrategy;
import org.apache.hc.client5.http.ssl.NoopHostnameVerifier;
import org.apache.hc.client5.http.ssl.TlsSocketStrategy;
import org.apache.hc.core5.http.URIScheme;
import org.apache.hc.core5.http.config.RegistryBuilder;
import org.apache.hc.core5.http.io.SocketConfig;
import org.apache.hc.core5.pool.PoolConcurrencyPolicy;
import org.apache.hc.core5.pool.PoolReusePolicy;
import org.apache.hc.core5.ssl.SSLContextBuilder;
import org.apache.hc.core5.util.TimeValue;
import org.apache.hc.core5.util.Timeout;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.cloud.openfeign.clientconfig.HttpClient5FeignConfiguration;
import org.springframework.cloud.openfeign.support.FeignHttpClientProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.net.ssl.SSLContext;
import java.net.Proxy;
import java.net.Socket;
import java.security.GeneralSecurityException;

/**
 * {@code base-feign-starter} 自动装配配置：
 * <ul>
 *     <li>注册统一链路与鉴权透传拦截器 {@link FeignTraceAndAuthRequestInterceptor}；</li>
 *     <li>注册统一错误信封解码器 {@link ApiResponseErrorDecoder}；</li>
 *     <li>通过 Spring Cloud OpenFeign 官方 {@link HttpClient5FeignConfiguration.HttpClientBuilderCustomizer}
 *     与直连 {@link HttpClientConnectionManager} 强制关闭 3xx 自动重定向并双层绕过 OS/JVM HTTP 与 SOCKS 系统代理，
 *     防止内部服务令牌泄露及代理断链引发 {@code NoHttpResponseException}。</li>
 * </ul>
 */
@AutoConfiguration(beforeName = {
        "org.springframework.cloud.openfeign.FeignAutoConfiguration",
        "org.springframework.cloud.openfeign.loadbalancer.FeignLoadBalancerAutoConfiguration"
})
@ConditionalOnClass({Feign.class, RequestInterceptor.class})
@EnableConfigurationProperties(FeignCommonProperties.class)
@ConditionalOnProperty(
        prefix = "base.feign",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true
)
public class BaseFeignAutoConfiguration {

    /**
     * 注册全局 Feign 请求拦截器，自动透传链路追踪头、用户上下文头并注入内部服务令牌。
     */
    @Bean
    @ConditionalOnMissingBean(FeignTraceAndAuthRequestInterceptor.class)
    public FeignTraceAndAuthRequestInterceptor feignTraceAndAuthRequestInterceptor(
            FeignCommonProperties properties,
            ObjectProvider<SecurityProperties> securityPropertiesProvider
    ) {
        return new FeignTraceAndAuthRequestInterceptor(properties, securityPropertiesProvider.getIfAvailable());
    }

    /**
     * 注册统一错误信封解码器，将下游错误映射为 {@code FeignDownstreamException}（{@code BusinessException}）。
     */
    @Bean
    @ConditionalOnMissingBean(ErrorDecoder.class)
    public ErrorDecoder apiResponseErrorDecoder(
            ObjectProvider<ObjectMapper> objectMapperProvider,
            FeignCommonProperties properties
    ) {
        ObjectMapper objectMapper = objectMapperProvider.getIfAvailable(ObjectMapper::new);
        return new ApiResponseErrorDecoder(objectMapper, properties.getMaxErrorBodyBytes());
    }

    /**
     * 为 OpenFeign 底层 Apache HttpClient 5 禁用自动重定向处理，避免认证头或 Cookie 在 301/302 跳转中意外外泄。
     */
    @Bean
    @ConditionalOnClass({HttpClient5FeignConfiguration.class, HttpClientBuilder.class})
    @ConditionalOnMissingBean(name = "baseDisableRedirectHc5Customizer")
    @ConditionalOnProperty(
            prefix = "base.feign",
            name = "disable-redirects",
            havingValue = "true",
            matchIfMissing = true
    )
    public HttpClient5FeignConfiguration.HttpClientBuilderCustomizer baseDisableRedirectHc5Customizer() {
        return HttpClientBuilder::disableRedirectHandling;
    }

    /**
     * OpenFeign Apache HttpClient 5 内部直连防代理劫持配置：
     * <ul>
     *     <li>应用层（HTTP/HTTPS）：通过 {@link DefaultRoutePlanner} 覆盖 {@code useSystemProperties()} 默认装配的
     *     {@code SystemDefaultRoutePlanner}，严禁经由 HTTP 系统代理转发内部流量；</li>
     *     <li>传输层（Socket/SOCKS）：通过 {@link Proxy#NO_PROXY} 构造底层直连套接字，彻底阻断 JDK {@code SocksSocketImpl}
     *     回退读取宿主机 SOCKS5 系统代理，避免连接池复用半关闭代理 socket 触发 {@code NoHttpResponseException}。</li>
     * </ul>
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass({
            HttpClient5FeignConfiguration.class,
            HttpClientBuilder.class,
            DefaultRoutePlanner.class,
            PoolingHttpClientConnectionManagerBuilder.class
    })
    @ConditionalOnProperty(
            prefix = "base.feign",
            name = "bypass-system-proxy",
            havingValue = "true",
            matchIfMissing = true
    )
    static class DirectRouteHc5Configuration {

        @Bean
        @ConditionalOnMissingBean(name = "baseDirectRouteHc5Customizer")
        HttpClient5FeignConfiguration.HttpClientBuilderCustomizer baseDirectRouteHc5Customizer() {
            return builder -> builder.setRoutePlanner(new DefaultRoutePlanner(DefaultSchemePortResolver.INSTANCE));
        }

        @Bean
        @ConditionalOnMissingBean(HttpClientConnectionManager.class)
        @ConditionalOnProperty(
                value = "spring.cloud.openfeign.httpclient.hc5.enabled",
                havingValue = "true",
                matchIfMissing = true
        )
        HttpClientConnectionManager baseDirectHc5ConnectionManager(
                ObjectProvider<FeignHttpClientProperties> propertiesProvider
        ) {
            FeignHttpClientProperties props = propertiesProvider.getIfAvailable(FeignHttpClientProperties::new);
            FeignHttpClientProperties.Hc5Properties hc5 = props.getHc5();
            PoolingHttpClientConnectionManagerBuilder builder = new PoolingHttpClientConnectionManagerBuilder() {
                @Override
                protected HttpClientConnectionOperator createConnectionOperator(
                        SchemePortResolver schemePortResolver,
                        DnsResolver dnsResolver,
                        TlsSocketStrategy tlsSocketStrategy
                ) {
                    return new DefaultHttpClientConnectionOperator(
                            ignoredProxy -> new Socket(Proxy.NO_PROXY),
                            schemePortResolver,
                            dnsResolver,
                            RegistryBuilder.<TlsSocketStrategy>create()
                                    .register(URIScheme.HTTPS.id, tlsSocketStrategy)
                                    .build()
                    );
                }
            };
            if (props.isDisableSslValidation()) {
                builder.setTlsSocketStrategy(buildTrustAllTlsStrategy());
            }
            return builder
                    .setMaxConnTotal(props.getMaxConnections())
                    .setMaxConnPerRoute(props.getMaxConnectionsPerRoute())
                    .setConnPoolPolicy(PoolReusePolicy.valueOf(hc5.getPoolReusePolicy().name()))
                    .setPoolConcurrencyPolicy(PoolConcurrencyPolicy.valueOf(hc5.getPoolConcurrencyPolicy().name()))
                    .setDefaultSocketConfig(SocketConfig.custom()
                            .setSoTimeout(Timeout.of(hc5.getSocketTimeout(), hc5.getSocketTimeoutUnit()))
                            .build())
                    .setDefaultConnectionConfig(ConnectionConfig.custom()
                            .setTimeToLive(TimeValue.of(props.getTimeToLive(), props.getTimeToLiveUnit()))
                            .build())
                    .build();
        }

        private static TlsSocketStrategy buildTrustAllTlsStrategy() {
            try {
                SSLContext sslContext = SSLContextBuilder.create()
                        .loadTrustMaterial(null, (chain, authType) -> true)
                        .build();
                return new DefaultClientTlsStrategy(sslContext, NoopHostnameVerifier.INSTANCE);
            } catch (GeneralSecurityException ex) {
                throw new IllegalStateException("初始化 OpenFeign HttpClient5 TLS 策略失败", ex);
            }
        }
    }
}
