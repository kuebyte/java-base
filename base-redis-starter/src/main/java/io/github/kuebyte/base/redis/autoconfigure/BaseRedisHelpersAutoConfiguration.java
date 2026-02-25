package io.github.kuebyte.base.redis.autoconfigure;

import io.github.kuebyte.base.redis.DistributedLockAspect;
import io.github.kuebyte.base.redis.DistributedLockHelper;
import io.github.kuebyte.base.redis.LuaScriptExecutor;
import io.github.kuebyte.base.redis.RedisBatchHelper;
import io.github.kuebyte.base.redis.RedisRateLimiter;
import org.aspectj.lang.ProceedingJoinPoint;
import org.redisson.api.RedissonClient;
import org.redisson.spring.data.connection.RedissonConnectionFactory;
import org.redisson.spring.starter.RedissonAutoConfigurationV2;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * Redisson 后置自动装配配置（独立顶层类，确保严格在 {@link RedissonAutoConfigurationV2} 注册 {@link RedissonClient} 之后评估）：
 * 兜底装配 {@link RedissonConnectionFactory}、{@link StringRedisTemplate}、{@link LuaScriptExecutor}、
 * {@link DistributedLockHelper}、{@link DistributedLockAspect}、{@link RedisRateLimiter} 及 {@link RedisBatchHelper}。
 */
@AutoConfiguration(after = RedissonAutoConfigurationV2.class)
@ConditionalOnClass(RedissonClient.class)
public class BaseRedisHelpersAutoConfiguration {

    @Bean
    @ConditionalOnBean(RedissonClient.class)
    @ConditionalOnMissingBean(RedisConnectionFactory.class)
    public RedissonConnectionFactory baseRedissonConnectionFactory(RedissonClient redissonClient) {
        return new RedissonConnectionFactory(redissonClient);
    }

    @Bean
    @ConditionalOnBean(RedisConnectionFactory.class)
    @ConditionalOnMissingBean(StringRedisTemplate.class)
    public StringRedisTemplate baseStringRedisTemplate(RedisConnectionFactory connectionFactory) {
        return new StringRedisTemplate(connectionFactory);
    }

    @Bean
    @ConditionalOnBean(RedissonClient.class)
    @ConditionalOnMissingBean(LuaScriptExecutor.class)
    public LuaScriptExecutor luaScriptExecutor(RedissonClient redissonClient) {
        return new LuaScriptExecutor(redissonClient);
    }

    @Bean
    @ConditionalOnBean(RedissonClient.class)
    @ConditionalOnMissingBean(DistributedLockHelper.class)
    public DistributedLockHelper distributedLockHelper(RedissonClient redissonClient) {
        return new DistributedLockHelper(redissonClient);
    }

    @Bean
    @ConditionalOnClass(ProceedingJoinPoint.class)
    @ConditionalOnBean(RedissonClient.class)
    @ConditionalOnMissingBean(DistributedLockAspect.class)
    public DistributedLockAspect distributedLockAspect(DistributedLockHelper distributedLockHelper) {
        return new DistributedLockAspect(distributedLockHelper);
    }

    @Bean
    @ConditionalOnBean(RedissonClient.class)
    @ConditionalOnMissingBean(RedisRateLimiter.class)
    public RedisRateLimiter redisRateLimiter(LuaScriptExecutor luaScriptExecutor) {
        return new RedisRateLimiter(luaScriptExecutor);
    }

    @Bean
    @ConditionalOnBean(RedissonClient.class)
    @ConditionalOnMissingBean(RedisBatchHelper.class)
    public RedisBatchHelper redisBatchHelper(RedissonClient redissonClient) {
        return new RedisBatchHelper(redissonClient);
    }
}
