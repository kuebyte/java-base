package io.github.kuebyte.base.redis;

import org.redisson.client.codec.StringCodec;
import org.redisson.config.Config;
import org.redisson.config.SingleServerConfig;

/**
 * Redisson 配置定制工具：全局强制使用 {@link StringCodec#INSTANCE}，
 * 杜绝二进制序列化或 {@code @class} 类型头写入，确保 Redis 中仅存储干净、可读的 UTF-8 字符串与 JSON 载荷。
 */
public final class RedissonConfigFactory {

    private RedissonConfigFactory() {
    }

    /**
     * 对已有 Redisson Config 强制施加 {@link StringCodec#INSTANCE}、规范空密码并应用连接池与看门狗参数。
     */
    public static void enforceCodecAndDefaults(Config config, BaseRedisProperties properties) {
        if (config == null) {
            return;
        }
        // 全局强制纯 UTF-8 字符串编解码，彻底禁止 Redisson 默认的二进制 / @class 头
        config.setCodec(StringCodec.INSTANCE);

        BaseRedisProperties props = properties != null ? properties : new BaseRedisProperties();
        if (props.getLockWatchdogTimeoutMs() > 0L) {
            config.setLockWatchdogTimeout(props.getLockWatchdogTimeoutMs());
        }

        if (config.isSingleConfig()) {
            SingleServerConfig single = config.useSingleServer();
            // 规范化空字符串密码与用户名，避免向无密码本地 Redis 发送非法 AUTH 命令
            if (single.getPassword() != null && single.getPassword().isEmpty()) {
                single.setPassword(null);
            }
            if (single.getUsername() != null && single.getUsername().isBlank()) {
                single.setUsername(null);
            }
            if (props.getConnectionPoolSize() > 0) {
                single.setConnectionPoolSize(props.getConnectionPoolSize());
            }
            if (props.getConnectionMinimumIdleSize() > 0) {
                single.setConnectionMinimumIdleSize(
                        Math.min(props.getConnectionMinimumIdleSize(), single.getConnectionPoolSize()));
            }
            if (props.getIdleConnectionTimeoutMs() > 0) {
                single.setIdleConnectionTimeout(props.getIdleConnectionTimeoutMs());
            }
            if (props.getRetryAttempts() >= 0) {
                single.setRetryAttempts(props.getRetryAttempts());
            }
            if (props.getRetryIntervalMs() > 0) {
                single.setRetryInterval(props.getRetryIntervalMs());
            }
        }
    }
}
