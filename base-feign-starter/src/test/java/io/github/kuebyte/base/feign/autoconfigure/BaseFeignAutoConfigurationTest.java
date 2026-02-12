package io.github.kuebyte.base.feign.autoconfigure;

import com.sun.net.httpserver.HttpServer;
import feign.Client;
import feign.Request;
import feign.Response;
import feign.codec.ErrorDecoder;
import feign.hc5.ApacheHttp5Client;
import io.github.kuebyte.base.feign.codec.ApiResponseErrorDecoder;
import io.github.kuebyte.base.feign.interceptor.FeignTraceAndAuthRequestInterceptor;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClientBuilder;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.io.HttpClientConnectionManager;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.cloud.openfeign.FeignAutoConfiguration;
import org.springframework.cloud.openfeign.clientconfig.HttpClient5FeignConfiguration;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link BaseFeignAutoConfiguration} 自动装配与 HttpClient5 禁止自动重定向、双层防代理端到端测试。
 */
class BaseFeignAutoConfigurationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(BaseFeignAutoConfiguration.class));

    @Test
    void shouldAutoConfigureInterceptorErrorDecoderAndHc5Customizers() {
        contextRunner
                .withPropertyValues("base.feign.internal-token=test-token")
                .run(context -> {
                    assertThat(context).hasSingleBean(FeignTraceAndAuthRequestInterceptor.class);
                    assertThat(context).hasSingleBean(ErrorDecoder.class);
                    assertThat(context.getBean(ErrorDecoder.class)).isInstanceOf(ApiResponseErrorDecoder.class);
                    assertThat(context).hasBean("baseDisableRedirectHc5Customizer");
                    assertThat(context).hasBean("baseDirectRouteHc5Customizer");
                    assertThat(context).hasBean("baseDirectHc5ConnectionManager");
                    assertThat(context).hasSingleBean(HttpClientConnectionManager.class);
                });

        contextRunner
                .withPropertyValues("base.feign.disable-redirects=false")
                .run(context -> {
                    assertThat(context).doesNotHaveBean("baseDisableRedirectHc5Customizer");
                    assertThat(context).hasBean("baseDirectRouteHc5Customizer");
                    assertThat(context).hasBean("baseDirectHc5ConnectionManager");
                });

        contextRunner
                .withPropertyValues(
                        "base.feign.disable-redirects=false",
                        "base.feign.bypass-system-proxy=false"
                )
                .run(context -> {
                    assertThat(context)
                            .doesNotHaveBean(HttpClient5FeignConfiguration.HttpClientBuilderCustomizer.class);
                    assertThat(context).doesNotHaveBean("baseDirectHc5ConnectionManager");
                });
    }

    @Test
    void shouldNotFollow302RedirectSoTokensCannotLeakAcrossHops() throws Exception {
        AtomicBoolean redirectTargetHit = new AtomicBoolean(false);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();

        server.createContext("/start", exchange -> {
            exchange.getResponseHeaders().add("Location", "http://127.0.0.1:" + port + "/leaked-target");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/leaked-target", exchange -> {
            redirectTargetHit.set(true);
            byte[] body = "should-never-be-called".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();

        try {
            HttpClientBuilder builder = HttpClients.custom();
            new BaseFeignAutoConfiguration().baseDisableRedirectHc5Customizer().customize(builder);
            try (CloseableHttpClient hc5 = builder.build()) {
                ApacheHttp5Client feignClient = new ApacheHttp5Client(hc5);
                Map<String, Collection<String>> headers = Map.of(
                        "Authorization", List.of("Bearer secret-jwt"),
                        "X-Internal-Token", List.of("secret-internal")
                );
                Request request = Request.create(
                        Request.HttpMethod.GET,
                        "http://127.0.0.1:" + port + "/start",
                        headers,
                        null,
                        StandardCharsets.UTF_8,
                        null
                );
                // 即使单次调用 Options 误设 followRedirects=true，客户端级 disableRedirectHandling 仍彻底阻断跳转
                Request.Options options = new Request.Options(
                        2000, TimeUnit.MILLISECONDS,
                        2000, TimeUnit.MILLISECONDS,
                        true
                );

                try (Response response = feignClient.execute(request, options)) {
                    assertThat(response.status()).isEqualTo(302);
                    assertThat(redirectTargetHit.get()).isFalse();
                }
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void shouldBypassBothHttpAndSocksJvmSystemProxyUnderSpringCloudFeignAutoConfiguration() throws Exception {
        AtomicBoolean proxyConsulted = new AtomicBoolean(false);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        server.createContext("/internal/batch", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] body = "{\"code\":0}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();

        ProxySelector previousSelector = ProxySelector.getDefault();
        ProxySelector.setDefault(new ProxySelector() {
            @Override
            public List<Proxy> select(URI uri) {
                proxyConsulted.set(true);
                Proxy.Type type = "socket".equalsIgnoreCase(uri.getScheme()) ? Proxy.Type.SOCKS : Proxy.Type.HTTP;
                return List.of(new Proxy(type, new InetSocketAddress("127.0.0.1", 1)));
            }

            @Override
            public void connectFailed(URI uri, SocketAddress sa, IOException ioe) {
                proxyConsulted.set(true);
            }
        });

        try {
            // 使用真实 Spring Cloud FeignAutoConfiguration + BaseFeignAutoConfiguration 端到端装配并复用连接池发两次 POST
            new ApplicationContextRunner()
                    .withConfiguration(AutoConfigurations.of(
                            BaseFeignAutoConfiguration.class,
                            FeignAutoConfiguration.class
                    ))
                    .withPropertyValues(
                            "spring.cloud.openfeign.httpclient.hc5.enabled=true",
                            "spring.cloud.openfeign.httpclient.max-connections=32",
                            "spring.cloud.openfeign.httpclient.max-connections-per-route=16"
                    )
                    .run(context -> {
                        assertThat(context).hasBean("baseDirectHc5ConnectionManager");
                        assertThat(context).hasSingleBean(HttpClientConnectionManager.class);
                        Client feignClient = context.getBean(Client.class);
                        assertThat(feignClient).isInstanceOf(ApacheHttp5Client.class);

                        Request.Options options = new Request.Options(
                                2000, TimeUnit.MILLISECONDS,
                                2000, TimeUnit.MILLISECONDS,
                                false
                        );
                        for (int i = 0; i < 2; i++) {
                            Request request = Request.create(
                                    Request.HttpMethod.POST,
                                    "http://127.0.0.1:" + port + "/internal/batch",
                                    Map.of(
                                            "Content-Type", List.of("application/json"),
                                            "X-Internal-Token", List.of("secret-internal")
                                    ),
                                    "{\"ids\":[1]}".getBytes(StandardCharsets.UTF_8),
                                    StandardCharsets.UTF_8,
                                    null
                            );
                            try (Response response = feignClient.execute(request, options)) {
                                assertThat(response.status()).isEqualTo(200);
                            }
                        }
                        assertThat(proxyConsulted.get()).isFalse();
                    });
        } finally {
            ProxySelector.setDefault(previousSelector);
            server.stop(0);
        }
    }
}
