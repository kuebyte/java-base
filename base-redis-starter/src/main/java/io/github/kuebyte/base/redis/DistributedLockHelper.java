package io.github.kuebyte.base.redis;

import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;

import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * 基于 Redisson {@link RLock} 的分布式锁助手：
 * <ul>
 *     <li>Watchdog 自动续期模式（leaseTime = -1）：适合执行时长不确定的临界任务；</li>
 *     <li>固定 TTL 非续期租约锁（leaseTime > 0）：适合幂等去重、定时任务抢占等明确租期场景。</li>
 * </ul>
 */
public class DistributedLockHelper {

    private final RedissonClient redissonClient;

    public DistributedLockHelper(RedissonClient redissonClient) {
        if (redissonClient == null) {
            throw new IllegalArgumentException("redis: redissonClient 不能为空");
        }
        this.redissonClient = redissonClient;
    }

    /**
     * 获取指定 Key 对应的可重入分布式锁句柄。
     */
    public RLock getLock(String lockKey) {
        if (lockKey == null || lockKey.isBlank()) {
            throw new IllegalArgumentException("redis: lockKey 不能为空");
        }
        return redissonClient.getLock(lockKey.trim());
    }

    /**
     * 尝试获取启用 Watchdog 自动续期的分布式锁（leaseTime 固定为 -1）。
     */
    public boolean tryLockWithWatchdog(String lockKey, long waitTime, TimeUnit unit) {
        RLock lock = getLock(lockKey);
        try {
            return lock.tryLock(Math.max(waitTime, 0L), -1L, unit);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * 尝试获取指定固定租约 TTL 的非续期分布式锁。
     */
    public boolean tryLockWithLease(String lockKey, long waitTime, long leaseTime, TimeUnit unit) {
        if (leaseTime <= 0L) {
            throw new IllegalArgumentException("redis: 租约锁 leaseTime 必须大于 0");
        }
        RLock lock = getLock(lockKey);
        try {
            return lock.tryLock(Math.max(waitTime, 0L), leaseTime, unit);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * 在 Watchdog 自动续期锁保护下执行带返回值的临界区，抢锁失败返回 {@link Optional#empty()}。
     */
    public <T> Optional<T> executeWithWatchdogLock(String lockKey, long waitTime, TimeUnit unit, Supplier<T> action) {
        RLock lock = getLock(lockKey);
        boolean locked;
        try {
            locked = lock.tryLock(Math.max(waitTime, 0L), -1L, unit);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
        if (!locked) {
            return Optional.empty();
        }
        try {
            return Optional.ofNullable(action.get());
        } finally {
            unlockSafely(lock);
        }
    }

    /**
     * 在 Watchdog 自动续期锁保护下执行无返回值任务，返回是否成功抢到锁并执行。
     */
    public boolean runWithWatchdogLock(String lockKey, long waitTime, TimeUnit unit, Runnable action) {
        RLock lock = getLock(lockKey);
        boolean locked;
        try {
            locked = lock.tryLock(Math.max(waitTime, 0L), -1L, unit);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return false;
        }
        if (!locked) {
            return false;
        }
        try {
            action.run();
            return true;
        } finally {
            unlockSafely(lock);
        }
    }

    /**
     * 在固定 TTL 租约锁保护下执行带返回值的临界区，抢锁失败返回 {@link Optional#empty()}。
     */
    public <T> Optional<T> executeWithLeaseLock(
            String lockKey,
            long waitTime,
            long leaseTime,
            TimeUnit unit,
            Supplier<T> action
    ) {
        if (leaseTime <= 0L) {
            throw new IllegalArgumentException("redis: 租约锁 leaseTime 必须大于 0");
        }
        RLock lock = getLock(lockKey);
        boolean locked;
        try {
            locked = lock.tryLock(Math.max(waitTime, 0L), leaseTime, unit);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
        if (!locked) {
            return Optional.empty();
        }
        try {
            return Optional.ofNullable(action.get());
        } finally {
            unlockSafely(lock);
        }
    }

    /**
     * 在固定 TTL 租约锁保护下执行无返回值任务，返回是否成功抢到锁并执行。
     */
    public boolean runWithLeaseLock(
            String lockKey,
            long waitTime,
            long leaseTime,
            TimeUnit unit,
            Runnable action
    ) {
        if (leaseTime <= 0L) {
            throw new IllegalArgumentException("redis: 租约锁 leaseTime 必须大于 0");
        }
        RLock lock = getLock(lockKey);
        boolean locked;
        try {
            locked = lock.tryLock(Math.max(waitTime, 0L), leaseTime, unit);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return false;
        }
        if (!locked) {
            return false;
        }
        try {
            action.run();
            return true;
        } finally {
            unlockSafely(lock);
        }
    }

    /**
     * 安全释放锁：仅在当前线程确实持有该锁时释放，防止租约过期后误抛 IllegalMonitorStateException。
     */
    public void unlockSafely(RLock lock) {
        if (lock != null && lock.isHeldByCurrentThread()) {
            lock.unlock();
        }
    }
}
