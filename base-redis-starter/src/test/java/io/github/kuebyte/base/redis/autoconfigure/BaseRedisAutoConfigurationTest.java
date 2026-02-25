package io.github.kuebyte.base.redis.autoconfigure;

import io.github.kuebyte.base.redis.DistributedLockAspect;
import io.github.kuebyte.base.redis.DistributedLockHelper;
import io.github.kuebyte.base.redis.LuaScriptExecutor;
import io.github.kuebyte.base.redis.RedisBatchHelper;
import io.github.kuebyte.base.redis.RedisRateLimiter;
import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.redisson.config.Config;
import org.redisson.spring.data.connection.RedissonConnectionFactory;
import org.redisson.spring.starter.RedissonAutoConfigurationCustomizer;
import org.redisson.spring.starter.RedissonAutoConfigurationV2;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.annotation.ImportCandidates;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.List;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * 回归验证 Redisson 前后置自动装配顺序：
 * 确保 {@link BaseRedisAutoConfiguration} 与 {@link BaseRedisHelpersAutoConfiguration}
 * 作为独立顶层类按 before/after 顺序加载，并成功装配全部公共 Redis Helper 与声明式锁切面 Bean。
 */
class BaseRedisAutoConfigurationTest {

    /**
     * 模拟 RedissonAutoConfigurationV2 在前置定制器之后、后置 Helper 之前注册 RedissonClient。
     */
    @AutoConfiguration(
            after = BaseRedisAutoConfiguration.class,
            before = BaseRedisHelpersAutoConfiguration.class
    )
    static class SimulatedRedissonClientAutoConfiguration {

        @Bean
        RedissonClient redissonClient(List<RedissonAutoConfigurationCustomizer> customizers) {
            Config config = new Config();
            config.useSingleServer().setAddress("redis://127.0.0.1:6379").setPassword("");
            for (RedissonAutoConfigurationCustomizer customizer : customizers) {
                customizer.customize(config);
            }
            assertThat(config.getCodec()).isSameAs(StringCodec.INSTANCE);
            assertThat(config.useSingleServer().getPassword()).isNull();
            return mock(RedissonClient.class);
        }
    }

    @Test
    void autoConfigurationImportsMustDeclareTwoIndependentTopLevelClasses() {
        ImportCandidates candidates = ImportCandidates.load(
                AutoConfiguration.class,
                BaseRedisAutoConfiguration.class.getClassLoader()
        );
        List<String> imported = StreamSupport.stream(candidates.spliterator(), false).toList();

        assertThat(imported)
                .contains(
                        BaseRedisAutoConfiguration.class.getName(),
                        BaseRedisHelpersAutoConfiguration.class.getName()
                )
                .doesNotContain(BaseRedisAutoConfiguration.class.getName() + "$BaseRedisHelpersAutoConfiguration");

        assertThat(BaseRedisHelpersAutoConfiguration.class.getDeclaringClass()).isNull();

        AutoConfiguration beforeMeta = BaseRedisAutoConfiguration.class.getAnnotation(AutoConfiguration.class);
        AutoConfiguration afterMeta = BaseRedisHelpersAutoConfiguration.class.getAnnotation(AutoConfiguration.class);
        assertThat(beforeMeta.before()).contains(RedissonAutoConfigurationV2.class);
        assertThat(afterMeta.after()).contains(RedissonAutoConfigurationV2.class);
    }

    @Test
    void shouldRegisterCustomizerAndAllRedisHelpersAcrossBeforeAfterOrder() {
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withPropertyValues(
                        "base.redis.connection-pool-size=48",
                        "base.redis.lock-watchdog-timeout-ms=25000"
                )
                .withConfiguration(AutoConfigurations.of(
                        BaseRedisAutoConfiguration.class,
                        SimulatedRedissonClientAutoConfiguration.class,
                        BaseRedisHelpersAutoConfiguration.class
                ));

        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(RedissonAutoConfigurationCustomizer.class);
            assertThat(context).hasSingleBean(RedissonClient.class);
            assertThat(context).hasSingleBean(RedissonConnectionFactory.class);
            assertThat(context).hasSingleBean(StringRedisTemplate.class);
            assertThat(context).hasSingleBean(LuaScriptExecutor.class);
            assertThat(context).hasSingleBean(DistributedLockHelper.class);
            assertThat(context).hasSingleBean(DistributedLockAspect.class);
            assertThat(context).hasSingleBean(RedisRateLimiter.class);
            assertThat(context).hasSingleBean(RedisBatchHelper.class);
        });
    }
}
