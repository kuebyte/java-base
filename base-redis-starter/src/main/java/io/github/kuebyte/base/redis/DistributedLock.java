package io.github.kuebyte.base.redis;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.util.concurrent.TimeUnit;

/**
 * 声明式分布式锁注解：基于 Redisson {@code RLock} 拦截方法执行并在结束时按当前线程持锁状态安全释放。
 * <p>
 * 示例：
 * <pre>{@code
 * @DistributedLock(key = "'score:batch:' + #cutoff", waitTime = 0, leaseTime = -1, failStrategy = DistributedLock.FailStrategy.SKIP)
 * public void runBatch(LocalDate cutoff) { ... }
 * }</pre>
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface DistributedLock {

    /**
     * 分布式锁 Key 或 SpEL 表达式（支持 {@code "'prefix:' + #arg"}、{@code "prefix:#{#arg}"} 或纯静态锁名）。
     */
    String key();

    /**
     * 可选锁 Key 固定前缀，若非空则自动拼接在解析后的 key 之前。
     */
    String prefix() default "";

    /**
     * 尝试抢锁的最大等待时长，默认 0（不等待，立即判定）。
     */
    long waitTime() default 0L;

    /**
     * 锁租约时长：小于等于 0（默认 -1）启用 Redisson Watchdog 自动续期；大于 0 则为固定 TTL 非续期租约锁。
     */
    long leaseTime() default -1L;

    /**
     * {@link #waitTime()} 与 {@link #leaseTime()} 的时间单位，默认为秒。
     */
    TimeUnit timeUnit() default TimeUnit.SECONDS;

    /**
     * 抢锁失败处理策略：默认抛出冲突业务异常，定时任务与幂等轮询场景可选择 {@link FailStrategy#SKIP} 静默跳过。
     */
    FailStrategy failStrategy() default FailStrategy.THROW_EXCEPTION;

    /**
     * 当 {@link #failStrategy()} 为 {@link FailStrategy#THROW_EXCEPTION} 时抛出异常的提示文案。
     */
    String failMessage() default "操作正在处理中，请稍后重试";

    /**
     * 抢锁失败处理策略枚举。
     */
    enum FailStrategy {
        /**
         * 抢锁失败时抛出 {@link io.github.kuebyte.base.core.exception.BusinessException}（HTTP 409 CONFLICT）
         */
        THROW_EXCEPTION,

        /**
         * 抢锁失败时记录 info 日志并静默跳过方法执行（基本类型返回默认值，Optional 返回 empty，其余引用类型返回 null）
         */
        SKIP
    }
}
