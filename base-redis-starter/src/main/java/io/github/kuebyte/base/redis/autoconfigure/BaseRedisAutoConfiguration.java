package io.github.kuebyte.base.redis.autoconfigure;

import io.github.kuebyte.base.redis.BaseRedisProperties;
import io.github.kuebyte.base.redis.RedissonConfigFactory;
import org.redisson.api.RedissonClient;
import org.redisson.spring.starter.RedissonAutoConfigurationCustomizer;
import org.redisson.spring.starter.RedissonAutoConfigurationV2;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

/**
 * 纯 Redisson 前置自动装配配置：
 * 在 {@link RedissonAutoConfigurationV2} 创建 {@link RedissonClient} 前注入定制器，
 * 全局强制 {@code StringCodec.INSTANCE} 并规范连接池与看门狗参数。
 */
@AutoConfiguration(before = RedissonAutoConfigurationV2.class)
@ConditionalOnClass(RedissonClient.class)
@EnableConfigurationProperties(BaseRedisProperties.class)
public class BaseRedisAutoConfiguration {

    /**
     * 注入 Redisson 全局定制器：强制 StringCodec.INSTANCE、清理空密码并同步连接池与 Watchdog 配置。
     */
    @Bean
    @ConditionalOnMissingBean(name = "baseRedissonStringCodecCustomizer")
    public RedissonAutoConfigurationCustomizer baseRedissonStringCodecCustomizer(
            BaseRedisProperties properties
    ) {
        return config -> RedissonConfigFactory.enforceCodecAndDefaults(config, properties);
    }
}
