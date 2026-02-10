package io.github.kuebyte.base.security.web;

import io.github.kuebyte.base.core.exception.BusinessException;
import io.github.kuebyte.base.security.autoconfigure.BaseSecurityAutoConfiguration;
import io.github.kuebyte.base.security.context.ContextPropagatingTaskDecorator;
import io.github.kuebyte.base.security.context.UserContext;
import io.github.kuebyte.base.security.context.UserContextHolder;
import io.github.kuebyte.base.security.internal.InternalTokenValidator;
import io.github.kuebyte.base.security.jwt.JwtTokenProvider;
import io.github.kuebyte.base.security.jwt.JwtTokenVerifier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 用户上下文、跨虚拟线程透传、@CurrentUser 参数解析器、ThreadLocal 清理过滤器及自动装配综合测试。
 */
class UserContextAndWebTest {

    private final WebApplicationContextRunner webContextRunner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(BaseSecurityAutoConfiguration.class));

    @AfterEach
    void tearDown() {
        UserContextHolder.clear();
        MDC.clear();
    }

    @Test
    void shouldRequireAuthenticatedUserContext() {
        assertThat(UserContextHolder.get()).isNull();
        assertThatThrownBy(UserContextHolder::require)
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getHttpStatus()).isEqualTo(401));

        UserContextHolder.set(UserContext.anonymous());
        assertThatThrownBy(UserContextHolder::require)
                .isInstanceOf(BusinessException.class);

        UserContext user = UserContext.builder()
                .userId(10086L)
                .spaceId(200L)
                .role("admin")
                .username("alice")
                .token("jwt-raw-token")
                .tokenId("jti-1")
                .authenticated(true)
                .build();
        UserContextHolder.set(user);
        assertThat(UserContextHolder.require()).isEqualTo(user);
        assertThat(UserContextHolder.getOptional()).contains(user);
    }

    @Test
    void shouldPropagateUserContextAndMdcAcrossVirtualAndPooledThreads() throws Exception {
        ContextPropagatingTaskDecorator decorator = new ContextPropagatingTaskDecorator();
        UserContext callerUser = UserContext.builder()
                .userId(42L)
                .spaceId(7L)
                .username("tester")
                .token("token-42")
                .authenticated(true)
                .build();
        UserContextHolder.set(callerUser);
        MDC.put("traceId", "trace-virtual-001");

        // 1. 虚拟线程执行器透传校验
        SimpleAsyncTaskExecutor virtualExecutor = new SimpleAsyncTaskExecutor("test-vt-");
        virtualExecutor.setVirtualThreads(true);
        virtualExecutor.setTaskDecorator(decorator);

        CompletableFuture<String> vtResult = CompletableFuture.supplyAsync(
                () -> UserContextHolder.require().getUserId() + ":" + MDC.get("traceId") + ":" + Thread.currentThread().isVirtual(),
                virtualExecutor
        );
        assertThat(vtResult.get()).isEqualTo("42:trace-virtual-001:true");

        // 2. 复用平台线程池时验证执行完毕后恢复原有上下文、不污染后续任务
        ExecutorService singleThread = Executors.newSingleThreadExecutor();
        try {
            UserContext priorWorkerUser = UserContext.builder().userId(999L).authenticated(true).build();
            singleThread.submit(() -> {
                UserContextHolder.set(priorWorkerUser);
                MDC.put("traceId", "prior-trace");
            }).get();

            AtomicReference<String> insideTask = new AtomicReference<>();
            Runnable decorated = decorator.decorate(() ->
                    insideTask.set(UserContextHolder.require().getUserId() + ":" + MDC.get("traceId"))
            );
            singleThread.submit(decorated).get();
            assertThat(insideTask.get()).isEqualTo("42:trace-virtual-001");

            // 确认池线程原有上下文已被正确还原
            String restored = singleThread.submit(
                    () -> UserContextHolder.require().getUserId() + ":" + MDC.get("traceId")
            ).get();
            assertThat(restored).isEqualTo("999:prior-trace");
        } finally {
            singleThread.shutdownNow();
        }
    }

    @Test
    void shouldResolveCurrentUserAnnotationAndCleanUpOnFilterExit() throws Exception {
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new DemoController())
                .setCustomArgumentResolvers(new CurrentUserArgumentResolver())
                .addFilters(new UserContextCleanupFilter())
                .build();

        // 可选 @CurrentUser(required = false) 在未登录时返回 anonymous
        mockMvc.perform(get("/demo/optional"))
                .andExpect(status().isOk())
                .andExpect(content().string("anonymous"));

        // 必选 @CurrentUser 在已注入上下文时正常解析，且请求结束后 Filter 必清理 ThreadLocal
        UserContextHolder.set(UserContext.builder()
                .userId(777L)
                .spaceId(10L)
                .authenticated(true)
                .build());
        mockMvc.perform(get("/demo/required"))
                .andExpect(status().isOk())
                .andExpect(content().string("777:10"));
        assertThat(UserContextHolder.get()).isNull();

        // 下游链路抛出异常时 Filter 依然确保清理 ThreadLocal
        UserContextCleanupFilter filter = new UserContextCleanupFilter();
        UserContextHolder.set(UserContext.builder().userId(888L).authenticated(true).build());
        MockFilterChain failingChain = new MockFilterChain() {
            @Override
            public void doFilter(jakarta.servlet.ServletRequest request, jakarta.servlet.ServletResponse response) {
                throw new IllegalStateException("boom");
            }
        };
        assertThatThrownBy(() -> filter.doFilter(new MockHttpServletRequest(), new MockHttpServletResponse(), failingChain))
                .isInstanceOf(IllegalStateException.class);
        assertThat(UserContextHolder.get()).isNull();
    }

    @Test
    void shouldAutoConfigureSecurityBeansConditionally() {
        // 未配置 jwt.secret 时跳过 JWT Bean，其余安全与 Web Bean 正常注册
        webContextRunner.run(context -> {
            assertThat(context).doesNotHaveBean(JwtTokenProvider.class);
            assertThat(context).doesNotHaveBean(JwtTokenVerifier.class);
            assertThat(context).hasSingleBean(InternalTokenValidator.class);
            assertThat(context).hasSingleBean(ContextPropagatingTaskDecorator.class);
            assertThat(context).hasSingleBean(CurrentUserArgumentResolver.class);
            assertThat(context).hasBean("baseUserContextCleanupFilterRegistration");
        });

        // 配置合法 >=32 字节密钥与自定义服务头名时自动注册 JWT 签发与验签 Bean 并生效
        webContextRunner
                .withPropertyValues(
                        "base.security.jwt.secret=dev-only-change-me-jwt-secret-32chars",
                        "base.security.jwt.issuer=auth-service",
                        "base.security.internal-token=shared-internal-token",
                        "base.security.service-name-header=X-Custom-Service-Name",
                        "base.security.service-token-header=X-Custom-Service-Token"
                )
                .run(context -> {
                    assertThat(context).hasSingleBean(JwtTokenProvider.class);
                    assertThat(context).hasSingleBean(JwtTokenVerifier.class);
                    InternalTokenValidator validator = context.getBean(InternalTokenValidator.class);
                    assertThat(validator.isValidToken("shared-internal-token")).isTrue();
                    assertThat(validator.getServiceNameHeader()).isEqualTo("X-Custom-Service-Name");
                    assertThat(validator.getServiceTokenHeader()).isEqualTo("X-Custom-Service-Token");
                });
    }

    @RestController
    static class DemoController {

        @GetMapping("/demo/required")
        String required(@CurrentUser UserContext user) {
            return user.getUserId() + ":" + user.getSpaceId();
        }

        @GetMapping("/demo/optional")
        String optional(@CurrentUser(required = false) UserContext user) {
            return user == null ? "anonymous" : String.valueOf(user.getUserId());
        }
    }
}
