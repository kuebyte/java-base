package io.github.kuebyte.base.redis;

import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;

import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 基于 {@link LuaScriptExecutor} 外置 Lua 脚本（{@code evalSha} + {@code StringCodec.INSTANCE}）的原子限流器，
 * 支持固定窗口与滑动窗口两种模式。
 */
public class RedisRateLimiter {

    /**
     * 固定窗口限流外置脚本路径
     */
    public static final String FIXED_WINDOW_SCRIPT = "lua/rate_limit_fixed_window.lua";

    /**
     * 滑动窗口限流外置脚本路径
     */
    public static final String SLIDING_WINDOW_SCRIPT = "lua/rate_limit_sliding_window.lua";

    /**
     * 进程内单调递增序列，与 ThreadLocalRandom 组合生成无锁唯一 ZSET 成员标识，避免高频调用 UUID 产生锁竞争。
     */
    private static final AtomicLong MEMBER_SEQUENCE = new AtomicLong(0L);

    private final LuaScriptExecutor luaScriptExecutor;

    public RedisRateLimiter(LuaScriptExecutor luaScriptExecutor) {
        if (luaScriptExecutor == null) {
            throw new IllegalArgumentException("redis: luaScriptExecutor 不能为空");
        }
        this.luaScriptExecutor = luaScriptExecutor;
    }

    /**
     * 兼容直接传入 {@link RedissonClient} 的构造方式，内部自动包装为 {@link LuaScriptExecutor}。
     */
    public RedisRateLimiter(RedissonClient redissonClient) {
        this(new LuaScriptExecutor(redissonClient));
    }

    /**
     * 执行原子固定窗口限流检查（通过外置 Lua 脚本走 evalSha）。
     */
    public RateLimitResult tryAcquireFixedWindow(String key, long limit, Duration window) {
        validateArgs(key, limit, window);
        long windowMs = window.toMillis();

        List<Object> raw = luaScriptExecutor.evalSha(
                FIXED_WINDOW_SCRIPT,
                RScript.Mode.READ_WRITE,
                RScript.ReturnType.MULTI,
                Collections.singletonList(key.trim()),
                String.valueOf(limit),
                String.valueOf(windowMs)
        );
        return parseScriptResult(raw, limit, windowMs);
    }

    /**
     * 执行原子滑动窗口限流检查（ZSET 精确滑动窗口，通过外置 Lua 脚本走 evalSha）。
     */
    public RateLimitResult tryAcquireSlidingWindow(String key, long limit, Duration window) {
        validateArgs(key, limit, window);
        long windowMs = window.toMillis();
        long nowMs = System.currentTimeMillis();
        String member = nextSlidingWindowMember(nowMs);

        List<Object> raw = luaScriptExecutor.evalSha(
                SLIDING_WINDOW_SCRIPT,
                RScript.Mode.READ_WRITE,
                RScript.ReturnType.MULTI,
                Collections.singletonList(key.trim()),
                String.valueOf(limit),
                String.valueOf(windowMs),
                String.valueOf(nowMs),
                member
        );
        return parseScriptResult(raw, limit, windowMs);
    }

    /**
     * 生成无锁、低开销且跨实例碰撞概率极低的滑动窗口成员 ID。
     */
    static String nextSlidingWindowMember(long nowMs) {
        String randomPart = Long.toUnsignedString(ThreadLocalRandom.current().nextLong(), 36);
        long seq = MEMBER_SEQUENCE.incrementAndGet();
        return nowMs + "-" + randomPart + "-" + seq;
    }

    private static void validateArgs(String key, long limit, Duration window) {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("redis: 限流 key 不能为空");
        }
        if (limit <= 0L) {
            throw new IllegalArgumentException("redis: 限流阈值 limit 必须大于 0");
        }
        if (window == null || window.toMillis() <= 0L) {
            throw new IllegalArgumentException("redis: 限流窗口 window 必须大于 0ms");
        }
    }

    private static RateLimitResult parseScriptResult(List<Object> raw, long limit, long defaultRetryMs) {
        if (raw == null || raw.size() < 3) {
            throw new IllegalStateException("redis: Lua 限流脚本返回格式异常: " + raw);
        }
        boolean allowed = toLong(raw.get(0)) == 1L;
        long current = toLong(raw.get(1));
        long retryMs = allowed ? 0L : Math.max(1L, toLong(raw.get(2)) > 0L ? toLong(raw.get(2)) : defaultRetryMs);
        long remaining = Math.max(0L, limit - current);
        return new RateLimitResult(allowed, current, remaining, retryMs);
    }

    private static long toLong(Object value) {
        if (value == null) {
            return 0L;
        }
        if (value instanceof Number number) {
            return number.longValue();
        }
        return Long.parseLong(value.toString().trim());
    }
}
