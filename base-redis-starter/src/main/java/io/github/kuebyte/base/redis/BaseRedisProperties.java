package io.github.kuebyte.base.redis;

import jakarta.validation.constraints.Min;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Redisson 扩展连接池与锁看门狗参数（绑定前缀：{@code base.redis}），基础地址与库号直接复用 {@code spring.data.redis.*}。
 */
@Data
@Validated
@ConfigurationProperties(prefix = "base.redis")
public class BaseRedisProperties {

    /**
     * 单节点连接池最大连接数
     */
    @Min(1)
    private int connectionPoolSize = 32;

    /**
     * 单节点连接池最小空闲连接数
     */
    @Min(0)
    private int connectionMinimumIdleSize = 8;

    /**
     * 空闲连接超时关闭时长（毫秒）
     */
    @Min(1)
    private int idleConnectionTimeoutMs = 10_000;

    /**
     * 命令失败重试次数
     */
    @Min(0)
    private int retryAttempts = 3;

    /**
     * 命令重试间隔（毫秒）
     */
    @Min(1)
    private int retryIntervalMs = 1_500;

    /**
     * 分布式锁 Watchdog 自动续期看门狗超时时长（毫秒，默认 30s，每 1/3 周期自动续期）
     */
    @Min(1_000)
    private long lockWatchdogTimeoutMs = 30_000L;
}
