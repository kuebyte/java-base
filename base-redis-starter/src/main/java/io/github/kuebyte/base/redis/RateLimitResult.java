package io.github.kuebyte.base.redis;

/**
 * Redis 限流判定结果。
 *
 * @param allowed      本次请求是否放行
 * @param currentCount 当前窗口内已累计请求次数
 * @param remaining    当前窗口剩余可用配额
 * @param retryAfterMs 被限流时建议客户端等待重试的毫秒数（放行时为 0）
 */
public record RateLimitResult(
        boolean allowed,
        long currentCount,
        long remaining,
        long retryAfterMs
) {
}
