package io.github.kuebyte.base.id;

import lombok.extern.slf4j.Slf4j;
import org.springframework.core.task.SimpleAsyncTaskExecutor;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * Leaf-Segment 双缓冲异步预取与动态步长发号器（支持可选 60 位 Feistel 双射混淆及 63 位正交 Snowflake 自动降级恢复）。
 * <p>
 * 并发与容灾设计：
 * <ul>
 *     <li>发号快路径仅执行 {@code AtomicReference.get()} 与 {@code AtomicLong.incrementAndGet()}，全程无锁；</li>
 *     <li>消耗达到 {@code preloadThreshold}（默认 20%）时单飞触发后台异步预取，并根据上一号段消耗耗时自适应扩缩容动态步长；</li>
 *     <li>若在途预取在降级状态下返回有效号段，立即原子热切回 Leaf 主路径并取消恢复探测，零号段浪费；</li>
 *     <li>号段耗尽等待超时、数据库故障或混淆范围越界均自动切入本地 Snowflake 降级模式并定期探活恢复。</li>
 * </ul>
 */
@Slf4j
public class LeafSegmentGenerator implements AutoCloseable {

    public static final double DEFAULT_PRELOAD_THRESHOLD = 0.2d;
    public static final long DEFAULT_SWITCH_WAIT_TIMEOUT_MS = 2000L;
    public static final long DEFAULT_RECOVER_INTERVAL_MS = 10000L;
    public static final int DEFAULT_LOAD_MAX_RETRIES = 3;
    public static final long DEFAULT_LOAD_RETRY_BASE_DELAY_MS = 50L;
    public static final long DEFAULT_PRELOAD_COOLDOWN_MS = 200L;
    public static final long DEFAULT_MAX_DYNAMIC_STEP = 1_000_000L;
    public static final long DEFAULT_EXPAND_THRESHOLD_MS = 900_000L;
    public static final long DEFAULT_SHRINK_THRESHOLD_MS = 1_800_000L;

    /**
     * 单个内存号段缓冲区，有效发号区间为 (minId, maxId]。
     */
    private static final class SegmentBuffer {
        final long minId;
        final long maxId;
        final AtomicLong cursor;
        final long preloadTriggerId;

        SegmentBuffer(long minId, long maxId, long preloadTriggerId) {
            this.minId = minId;
            this.maxId = maxId;
            this.cursor = new AtomicLong(minId);
            this.preloadTriggerId = preloadTriggerId;
        }
    }

    /**
     * 发号器运行配置参数。
     */
    public record Options(
            long step,
            String description,
            double preloadThreshold,
            long switchWaitTimeoutMs,
            long recoverIntervalMs,
            int loadMaxRetries,
            long loadRetryBaseDelayMs,
            long preloadCooldownMs,
            FeistelCipher cipher,
            boolean dynamicStepEnabled,
            long minDynamicStep,
            long maxDynamicStep,
            long expandThresholdMs,
            long shrinkThresholdMs,
            SnowflakeFallbackGenerator fallback
    ) {
        public static Options defaults() {
            return new Options(
                    JdbcSegmentStore.DEFAULT_STEP,
                    "",
                    DEFAULT_PRELOAD_THRESHOLD,
                    DEFAULT_SWITCH_WAIT_TIMEOUT_MS,
                    DEFAULT_RECOVER_INTERVAL_MS,
                    DEFAULT_LOAD_MAX_RETRIES,
                    DEFAULT_LOAD_RETRY_BASE_DELAY_MS,
                    DEFAULT_PRELOAD_COOLDOWN_MS,
                    null,
                    true,
                    JdbcSegmentStore.DEFAULT_STEP,
                    DEFAULT_MAX_DYNAMIC_STEP,
                    DEFAULT_EXPAND_THRESHOLD_MS,
                    DEFAULT_SHRINK_THRESHOLD_MS,
                    new SnowflakeFallbackGenerator()
            );
        }
    }

    private final String bizTag;
    private final SegmentStore store;
    private final long baseStep;
    private final String description;
    private final double preloadThreshold;
    private final long switchWaitTimeoutMs;
    private final long recoverIntervalMs;
    private final int loadMaxRetries;
    private final long loadRetryBaseDelayMs;
    private final long preloadCooldownMs;
    private final FeistelCipher cipher;
    private final boolean dynamicStepEnabled;
    private final long minDynamicStep;
    private final long maxDynamicStep;
    private final long expandThresholdMs;
    private final long shrinkThresholdMs;
    private final SnowflakeFallbackGenerator fallback;
    private final LongSupplier monotonicNanos;

    private final AtomicReference<SegmentBuffer> active = new AtomicReference<>();
    private final AtomicReference<SegmentBuffer> standby = new AtomicReference<>();
    private final ReentrantLock switchLock = new ReentrantLock();
    private final Condition stateChanged = switchLock.newCondition();

    private final AtomicLong currentDynamicStep = new AtomicLong();
    private final AtomicLong lastSegmentActivatedNanos = new AtomicLong(0L);

    private final AtomicBoolean isLoading = new AtomicBoolean(false);
    private final AtomicLong nextPreloadAfterNanos = new AtomicLong(0L);
    private final AtomicBoolean degraded = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private final Executor preloadExecutor;
    private final boolean ownsPreloadExecutor;
    private final ScheduledExecutorService recoverScheduler;
    private final boolean ownsRecoverScheduler;
    private final AtomicReference<ScheduledFuture<?>> recoverFuture = new AtomicReference<>();

    private final AtomicLong degradedCount = new AtomicLong(0L);
    private final AtomicLong lastDegradedAtMs = new AtomicLong(0L);
    private final AtomicLong totalAllocated = new AtomicLong(0L);
    private final AtomicLong totalIssued = new AtomicLong(0L);
    private final AtomicLong fallbackIssued = new AtomicLong(0L);
    private final AtomicLong preloadCount = new AtomicLong(0L);
    private final AtomicLong switchCount = new AtomicLong(0L);

    public LeafSegmentGenerator(String bizTag, SegmentStore store, Options options) {
        this(bizTag, store, options, null, null, System::nanoTime);
    }

    public LeafSegmentGenerator(
            String bizTag,
            SegmentStore store,
            Options options,
            Executor preloadExecutor,
            ScheduledExecutorService recoverScheduler
    ) {
        this(bizTag, store, options, preloadExecutor, recoverScheduler, System::nanoTime);
    }

    LeafSegmentGenerator(
            String bizTag,
            SegmentStore store,
            Options options,
            Executor preloadExecutor,
            ScheduledExecutorService recoverScheduler,
            LongSupplier monotonicNanos
    ) {
        if (bizTag == null || bizTag.isBlank()) {
            throw new IllegalArgumentException("biz_tag 不能为空");
        }
        Options opt = options != null ? options : Options.defaults();
        this.bizTag = bizTag.trim();
        this.store = store;
        this.baseStep = opt.step() > 1L ? opt.step() : JdbcSegmentStore.DEFAULT_STEP;
        this.description = opt.description() != null ? opt.description() : "";
        this.preloadThreshold = (opt.preloadThreshold() > 0d && opt.preloadThreshold() < 1d)
                ? opt.preloadThreshold() : DEFAULT_PRELOAD_THRESHOLD;
        this.switchWaitTimeoutMs = opt.switchWaitTimeoutMs() > 0L ? opt.switchWaitTimeoutMs() : DEFAULT_SWITCH_WAIT_TIMEOUT_MS;
        this.recoverIntervalMs = opt.recoverIntervalMs() > 0L ? opt.recoverIntervalMs() : DEFAULT_RECOVER_INTERVAL_MS;
        this.loadMaxRetries = opt.loadMaxRetries() > 0 ? opt.loadMaxRetries() : DEFAULT_LOAD_MAX_RETRIES;
        this.loadRetryBaseDelayMs = opt.loadRetryBaseDelayMs() >= 0L ? opt.loadRetryBaseDelayMs() : DEFAULT_LOAD_RETRY_BASE_DELAY_MS;
        this.preloadCooldownMs = opt.preloadCooldownMs() >= 0L ? opt.preloadCooldownMs() : DEFAULT_PRELOAD_COOLDOWN_MS;
        this.cipher = opt.cipher();
        this.dynamicStepEnabled = opt.dynamicStepEnabled();
        long resolvedMin = opt.minDynamicStep() > 1L ? opt.minDynamicStep() : this.baseStep;
        long resolvedMax = opt.maxDynamicStep() >= resolvedMin ? opt.maxDynamicStep() : Math.max(resolvedMin, DEFAULT_MAX_DYNAMIC_STEP);
        this.minDynamicStep = resolvedMin;
        this.maxDynamicStep = resolvedMax;
        this.expandThresholdMs = opt.expandThresholdMs() > 0L ? opt.expandThresholdMs() : DEFAULT_EXPAND_THRESHOLD_MS;
        this.shrinkThresholdMs = opt.shrinkThresholdMs() >= this.expandThresholdMs
                ? opt.shrinkThresholdMs()
                : Math.max(this.expandThresholdMs * 2L, DEFAULT_SHRINK_THRESHOLD_MS);
        this.fallback = opt.fallback() != null ? opt.fallback() : new SnowflakeFallbackGenerator();
        this.monotonicNanos = monotonicNanos != null ? monotonicNanos : System::nanoTime;
        this.currentDynamicStep.set(clampDynamicStep(this.baseStep));

        if (preloadExecutor != null) {
            this.preloadExecutor = preloadExecutor;
            this.ownsPreloadExecutor = false;
        } else {
            this.preloadExecutor = createDefaultPreloadExecutor("id-preload-" + this.bizTag + "-");
            this.ownsPreloadExecutor = true;
        }
        if (recoverScheduler != null) {
            this.recoverScheduler = recoverScheduler;
            this.ownsRecoverScheduler = false;
        } else {
            this.recoverScheduler = createDefaultRecoverScheduler("id-recover-" + this.bizTag);
            this.ownsRecoverScheduler = true;
        }

        initializeFirstSegment();
    }

    static SimpleAsyncTaskExecutor createDefaultPreloadExecutor(String threadNamePrefix) {
        SimpleAsyncTaskExecutor executor = new SimpleAsyncTaskExecutor(threadNamePrefix);
        executor.setVirtualThreads(true);
        executor.setTaskTerminationTimeout(2000L);
        return executor;
    }

    static ScheduledExecutorService createDefaultRecoverScheduler(String threadName) {
        ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, threadName);
            t.setDaemon(true);
            return t;
        });
        scheduler.setRemoveOnCancelPolicy(true);
        return scheduler;
    }

    private void initializeFirstSegment() {
        if (store == null) {
            log.warn("[id] biz_tag={} 未配置号段存储，直接运行在本地 Snowflake 降级模式", bizTag);
            triggerDegradation(new IllegalStateException("号段存储未配置"));
            return;
        }
        try {
            SegmentBuffer buf = loadSegmentFromStore(baseStep);
            active.set(buf);
            lastSegmentActivatedNanos.set(monotonicNanos.getAsLong());
            log.info("[id] biz_tag={} 初始化号段成功: [{}, {}], step={}, obfuscated={}",
                    bizTag, buf.minId + 1, buf.maxId, buf.maxId - buf.minId, cipher != null);
        } catch (Exception ex) {
            log.error("[id] biz_tag={} 初始号段加载失败，进入本地 Snowflake 降级模式: {}", bizTag, ex.getMessage());
            triggerDegradation(ex);
        }
    }

    /**
     * 获取单个分布式唯一正整数 ID。
     */
    public long nextId() {
        if (closed.get()) {
            throw new IllegalStateException("发号器已关闭 (biz_tag=" + bizTag + ")");
        }
        if (degraded.get()) {
            return issueDegradedId();
        }

        while (true) {
            if (closed.get()) {
                throw new IllegalStateException("发号器已关闭 (biz_tag=" + bizTag + ")");
            }
            if (degraded.get()) {
                return issueDegradedId();
            }

            SegmentBuffer current = active.get();
            if (current == null) {
                triggerDegradation(new IllegalStateException("活动号段为空"));
                return issueDegradedId();
            }

            // 无锁快路径：原子递增游标，有效区间为 (minId, maxId]
            long rawId = current.cursor.incrementAndGet();
            if (rawId <= current.maxId) {
                if (rawId >= current.preloadTriggerId) {
                    preloadNextSegmentIfNeeded(current, false);
                }
                return formatNormalIdOrDegrade(rawId);
            }

            // 当前号段已耗尽：尝试原子切换到已就绪备用号段
            if (trySwitchSegment(current)) {
                continue;
            }

            // 备用号段未就绪：触发单飞预取并等待切换或降级
            if (waitForSwitchOrDegrade(current)) {
                continue;
            }

            if (closed.get()) {
                throw new IllegalStateException("发号器已关闭 (biz_tag=" + bizTag + ")");
            }
            return issueDegradedId();
        }
    }

    /**
     * 批量获取 count 个分布式唯一正整数 ID。
     */
    public List<Long> nextIds(int count) {
        if (count <= 0) {
            return Collections.emptyList();
        }
        List<Long> ids = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            ids.add(nextId());
        }
        return ids;
    }

    /**
     * 当前是否处于本地 Snowflake 降级模式。
     */
    public boolean isDegraded() {
        return degraded.get();
    }

    /**
     * 返回当前发号器的运行时观测指标快照。
     */
    public GeneratorStats stats() {
        SegmentBuffer cur = active.get();
        long currentId = 0L;
        long segMin = 0L;
        long segMax = 0L;
        boolean standbyReady = false;
        if (cur != null) {
            currentId = Math.min(cur.cursor.get(), cur.maxId);
            segMin = cur.minId;
            segMax = cur.maxId;
            standbyReady = isStandbyReady(cur, standby.get());
        }
        return new GeneratorStats(
                bizTag,
                currentId,
                segMin,
                segMax,
                currentDynamicStep.get(),
                standbyReady,
                degraded.get(),
                degradedCount.get(),
                lastDegradedAtMs.get(),
                totalAllocated.get(),
                totalIssued.get(),
                fallbackIssued.get(),
                preloadCount.get(),
                switchCount.get()
        );
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        ScheduledFuture<?> future = recoverFuture.getAndSet(null);
        if (future != null) {
            future.cancel(true);
        }
        signalStateChanged();
        if (ownsRecoverScheduler) {
            recoverScheduler.shutdownNow();
        }
        if (ownsPreloadExecutor && preloadExecutor instanceof AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (Exception ex) {
                log.warn("[id] biz_tag={} 关闭本地预取执行器异常: {}", bizTag, ex.getMessage());
            }
        }
    }

    ScheduledExecutorService getRecoverScheduler() {
        return recoverScheduler;
    }

    Executor getPreloadExecutor() {
        return preloadExecutor;
    }

    private long formatNormalIdOrDegrade(long rawId) {
        try {
            long result;
            if (cipher != null) {
                result = cipher.obfuscate(rawId);
            } else {
                if (rawId <= 0L || rawId >= SnowflakeFallbackGenerator.DEGRADED_ID_MARKER) {
                    throw new IllegalStateException("原始号段 ID 超出正常正交位空间上限: rawId=" + rawId);
                }
                result = rawId;
            }
            totalIssued.incrementAndGet();
            return result;
        } catch (Exception ex) {
            log.error("[id] biz_tag={} 号段输出校验或混淆异常 (raw_id={})，切入 Snowflake 降级模式: {}",
                    bizTag, rawId, ex.getMessage());
            triggerDegradation(ex);
            return issueDegradedId();
        }
    }

    private long issueDegradedId() {
        long id = fallback.generateDegraded();
        fallbackIssued.incrementAndGet();
        return id;
    }

    private static boolean isStandbyReady(SegmentBuffer current, SegmentBuffer next) {
        return next != null && next != current && next.minId >= current.maxId;
    }

    private boolean needsPreload(SegmentBuffer seen) {
        return active.get() == seen && !isStandbyReady(seen, standby.get());
    }

    private long computeNextAllocationStep() {
        if (!dynamicStepEnabled) {
            return baseStep;
        }
        long current = currentDynamicStep.get();
        long activatedAt = lastSegmentActivatedNanos.get();
        if (activatedAt <= 0L) {
            return current;
        }
        long elapsedMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(monotonicNanos.getAsLong() - activatedAt));
        long nextStep = current;
        if (elapsedMs < expandThresholdMs) {
            long doubled = (current > Long.MAX_VALUE / 2L) ? maxDynamicStep : current * 2L;
            nextStep = Math.min(maxDynamicStep, doubled);
        } else if (elapsedMs > shrinkThresholdMs) {
            nextStep = Math.max(minDynamicStep, Math.max(2L, current / 2L));
        }
        nextStep = clampDynamicStep(nextStep);
        if (nextStep != current) {
            currentDynamicStep.set(nextStep);
            log.debug("[id] biz_tag={} 动态步长调整: {} -> {} (elapsedMs={})", bizTag, current, nextStep, elapsedMs);
        }
        return nextStep;
    }

    private long clampDynamicStep(long step) {
        return Math.min(maxDynamicStep, Math.max(minDynamicStep, step));
    }

    private void preloadNextSegmentIfNeeded(SegmentBuffer seen, boolean force) {
        if (store == null || closed.get() || degraded.get()) {
            return;
        }
        if (!needsPreload(seen)) {
            return;
        }
        if (!force) {
            long cooldownUntil = nextPreloadAfterNanos.get();
            if (cooldownUntil > 0L && monotonicNanos.getAsLong() < cooldownUntil) {
                return;
            }
        }
        if (!isLoading.compareAndSet(false, true)) {
            return;
        }

        // 双重检查，避免刚发布备用号段时重复申请
        switchLock.lock();
        boolean need;
        try {
            need = !closed.get() && !degraded.get() && needsPreload(seen);
        } finally {
            switchLock.unlock();
        }
        if (!need) {
            isLoading.set(false);
            return;
        }

        try {
            preloadExecutor.execute(this::runAsyncPreload);
        } catch (Exception ex) {
            isLoading.set(false);
            log.warn("[id] biz_tag={} 提交后台预取任务失败: {}", bizTag, ex.getMessage());
        }
    }

    private void runAsyncPreload() {
        try {
            long targetStep = computeNextAllocationStep();
            SegmentBuffer buf = loadSegmentWithRetry(targetStep);
            nextPreloadAfterNanos.set(0L);
            if (publishSegment(buf)) {
                preloadCount.incrementAndGet();
            }
        } catch (Exception ex) {
            if (closed.get()) {
                return;
            }
            SegmentBuffer cur = active.get();
            if (cur == null || cur.cursor.get() >= cur.maxId) {
                log.error("[id] biz_tag={} 后台申请号段失败且当前号段已耗尽，自动降级到 Snowflake: {}",
                        bizTag, ex.getMessage());
                triggerDegradation(ex);
            } else {
                nextPreloadAfterNanos.set(monotonicNanos.getAsLong() + TimeUnit.MILLISECONDS.toNanos(preloadCooldownMs));
                log.warn("[id] biz_tag={} 后台预加载下一号段失败，继续消耗当前余量: {}", bizTag, ex.getMessage());
            }
        } finally {
            isLoading.set(false);
            signalStateChanged();
        }
    }

    /**
     * 发布预取号段；若当前已因等待超时进入降级态，则利用该在途成功号段立即原子恢复 Leaf 主路径，避免浪费号段。
     */
    private boolean publishSegment(SegmentBuffer seg) {
        boolean healedFromDegraded = false;
        switchLock.lock();
        try {
            if (closed.get()) {
                return false;
            }
            SegmentBuffer current = active.get();
            if (degraded.get()) {
                if (current == null || current.cursor.get() >= current.maxId) {
                    active.set(seg);
                    standby.set(null);
                    lastSegmentActivatedNanos.set(monotonicNanos.getAsLong());
                } else if (seg.minId >= current.maxId) {
                    standby.set(seg);
                } else {
                    log.warn("[id] biz_tag={} 忽略降级期间返回的乱序号段 [{}, {}]", bizTag, seg.minId + 1, seg.maxId);
                    return false;
                }
                degraded.set(false);
                nextPreloadAfterNanos.set(0L);
                healedFromDegraded = true;
                stateChanged.signalAll();
            } else if (current == null) {
                active.set(seg);
                standby.set(null);
                lastSegmentActivatedNanos.set(monotonicNanos.getAsLong());
                stateChanged.signalAll();
            } else if (seg.minId < current.maxId) {
                log.warn("[id] biz_tag={} 忽略乱序/过期号段 [{}, {}]", bizTag, seg.minId + 1, seg.maxId);
                return false;
            } else {
                standby.set(seg);
                stateChanged.signalAll();
            }
        } finally {
            switchLock.unlock();
        }

        if (healedFromDegraded) {
            cancelRecoverFuture();
            log.info("[id] biz_tag={} 在途预取号段成功 [{}, {}]，已即时切回 Leaf-Segment 主路径",
                    bizTag, seg.minId + 1, seg.maxId);
        }
        return true;
    }

    private boolean trySwitchSegment(SegmentBuffer seen) {
        switchLock.lock();
        try {
            if (active.get() != seen) {
                return true;
            }
            SegmentBuffer next = standby.get();
            if (seen.cursor.get() >= seen.maxId && isStandbyReady(seen, next)) {
                active.set(next);
                standby.set(null);
                lastSegmentActivatedNanos.set(monotonicNanos.getAsLong());
                switchCount.incrementAndGet();
                stateChanged.signalAll();
                log.debug("[id] biz_tag={} 切换双缓冲号段成功: [{}, {}]", bizTag, next.minId + 1, next.maxId);
                return true;
            }
            return false;
        } finally {
            switchLock.unlock();
        }
    }

    private boolean waitForSwitchOrDegrade(SegmentBuffer seen) {
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(switchWaitTimeoutMs);
        while (true) {
            if (closed.get() || degraded.get()) {
                return false;
            }
            if (store == null) {
                triggerDegradation(new IllegalStateException("号段存储为空"));
                return false;
            }

            // 强制触发一次单飞预取
            preloadNextSegmentIfNeeded(seen, true);

            switchLock.lock();
            try {
                if (closed.get() || degraded.get()) {
                    return false;
                }
                if (active.get() != seen) {
                    return true;
                }
                SegmentBuffer next = standby.get();
                if (isStandbyReady(seen, next)) {
                    active.set(next);
                    standby.set(null);
                    lastSegmentActivatedNanos.set(monotonicNanos.getAsLong());
                    switchCount.incrementAndGet();
                    stateChanged.signalAll();
                    return true;
                }

                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0L) {
                    log.error("[id] biz_tag={} 等待号段切换超时 ({}ms)，自动降级到本地 Snowflake 发号",
                            bizTag, switchWaitTimeoutMs);
                    triggerDegradation(new IllegalStateException("等待号段切换超时"));
                    return false;
                }
                stateChanged.awaitNanos(remainingNanos);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return false;
            } finally {
                switchLock.unlock();
            }
        }
    }

    private void triggerDegradation(Throwable cause) {
        if (closed.get()) {
            return;
        }
        degradedCount.incrementAndGet();
        lastDegradedAtMs.set(System.currentTimeMillis());

        if (degraded.compareAndSet(false, true)) {
            log.error("[id] biz_tag={} 进入 Snowflake 本地降级模式，原因: {}",
                    bizTag, cause != null ? cause.getMessage() : "unknown");
            signalStateChanged();
            scheduleRecoveryProbe();
        }
    }

    private void scheduleRecoveryProbe() {
        if (store == null || closed.get()) {
            return;
        }
        ScheduledFuture<?> existing = recoverFuture.get();
        if (existing != null && !existing.isDone()) {
            return;
        }
        try {
            ScheduledFuture<?> future = recoverScheduler.scheduleWithFixedDelay(
                    this::dispatchRecoverProbe,
                    recoverIntervalMs,
                    recoverIntervalMs,
                    TimeUnit.MILLISECONDS
            );
            ScheduledFuture<?> prev = recoverFuture.getAndSet(future);
            if (prev != null && !prev.isDone()) {
                prev.cancel(false);
            }
            if (closed.get()) {
                cancelRecoverFuture();
            }
        } catch (Exception ex) {
            log.warn("[id] biz_tag={} 启动恢复探测任务失败: {}", bizTag, ex.getMessage());
        }
    }

    private void dispatchRecoverProbe() {
        if (closed.get() || !degraded.get()) {
            cancelRecoverFuture();
            return;
        }
        if (!isLoading.compareAndSet(false, true)) {
            return;
        }
        try {
            preloadExecutor.execute(this::runRecoverProbe);
        } catch (Exception ex) {
            isLoading.set(false);
            if (!closed.get()) {
                log.warn("[id] biz_tag={} 提交恢复探测任务失败: {}", bizTag, ex.getMessage());
            }
        }
    }

    private void runRecoverProbe() {
        try {
            if (closed.get() || !degraded.get()) {
                return;
            }
            SegmentBuffer buf = loadSegmentFromStore(currentDynamicStep.get());
            switchLock.lock();
            try {
                if (closed.get()) {
                    return;
                }
                SegmentBuffer current = active.get();
                if (current == null || current.cursor.get() >= current.maxId) {
                    active.set(buf);
                    standby.set(null);
                    lastSegmentActivatedNanos.set(monotonicNanos.getAsLong());
                } else if (buf.minId >= current.maxId) {
                    standby.set(buf);
                } else {
                    log.warn("[id] biz_tag={} 恢复号段 [{}, {}] 落后于当前活动段，放弃本次切换",
                            bizTag, buf.minId + 1, buf.maxId);
                    return;
                }
                degraded.set(false);
                nextPreloadAfterNanos.set(0L);
                stateChanged.signalAll();
            } finally {
                switchLock.unlock();
            }
            cancelRecoverFuture();
            log.info("[id] biz_tag={} 数据库已恢复，自动切回 Leaf-Segment 发号模式: [{}, {}]",
                    bizTag, buf.minId + 1, buf.maxId);
        } catch (Exception ex) {
            if (!closed.get()) {
                log.warn("[id] biz_tag={} 降级恢复探测失败，继续保持 Snowflake 降级模式: {}",
                        bizTag, ex.getMessage());
            }
        } finally {
            isLoading.set(false);
        }
    }

    private void cancelRecoverFuture() {
        ScheduledFuture<?> future = recoverFuture.getAndSet(null);
        if (future != null) {
            future.cancel(false);
        }
    }

    private SegmentBuffer loadSegmentWithRetry(long targetStep) {
        RuntimeException lastError = null;
        for (int attempt = 0; attempt < loadMaxRetries; attempt++) {
            try {
                return loadSegmentFromStore(targetStep);
            } catch (IllegalArgumentException ex) {
                throw ex;
            } catch (RuntimeException ex) {
                lastError = ex;
                if (attempt >= loadMaxRetries - 1) {
                    break;
                }
                long delayMs = loadRetryBaseDelayMs << attempt;
                if (delayMs > 0L) {
                    try {
                        Thread.sleep(delayMs);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw ex;
                    }
                }
            }
        }
        throw new IllegalStateException(
                "申请号段重试 " + loadMaxRetries + " 次后仍失败 (biz_tag=" + bizTag + ")", lastError);
    }

    private SegmentBuffer loadSegmentFromStore(long targetStep) {
        if (store == null) {
            throw new IllegalStateException("号段存储未配置");
        }
        IdSegment seg = store.allocateSegment(bizTag, targetStep, description);
        SegmentBuffer buf = buildSegmentBuffer(seg);
        totalAllocated.addAndGet(seg.step());
        return buf;
    }

    private SegmentBuffer buildSegmentBuffer(IdSegment seg) {
        if (seg == null || seg.step() <= 1L) {
            throw new IllegalArgumentException("号段步长 step 必须大于 1 (biz_tag=" + bizTag + ")");
        }
        long minId = seg.maxId() - seg.step();
        if (minId < 0L) {
            throw new IllegalStateException(
                    "非法号段区间 (biz_tag=" + bizTag + ", max_id=" + seg.maxId() + ", step=" + seg.step() + ")");
        }
        long triggerOffset = (long) Math.ceil(seg.step() * preloadThreshold);
        triggerOffset = Math.min(Math.max(triggerOffset, 1L), seg.step() - 1L);
        return new SegmentBuffer(minId, seg.maxId(), minId + triggerOffset);
    }

    private void signalStateChanged() {
        switchLock.lock();
        try {
            stateChanged.signalAll();
        } finally {
            switchLock.unlock();
        }
    }
}
