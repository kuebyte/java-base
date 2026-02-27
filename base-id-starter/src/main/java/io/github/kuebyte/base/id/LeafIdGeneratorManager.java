package io.github.kuebyte.base.id;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.context.SmartLifecycle;
import org.springframework.core.task.SimpleAsyncTaskExecutor;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 统一管理多业务标签的 Leaf-Segment 分布式发号管理器，支持按需懒加载与启动期异步预热。
 * <p>
 * 生命周期与资源收敛：
 * <ul>
 *     <li>所有业务标签共享单一恢复探测调度器、单一虚拟线程预取执行器与单一 Snowflake 降级器，避免线程膨胀；</li>
 *     <li>实现 {@link SmartLifecycle} 在容器启动阶段异步预热已声明标签，不阻塞 Bean 构造与服务启动；</li>
 *     <li>实现 {@link DisposableBean} 与 {@link AutoCloseable}，确保应用停机时优雅释放全部资源。</li>
 * </ul>
 */
@Slf4j
public class LeafIdGeneratorManager implements IdGenerator, SmartLifecycle, DisposableBean, AutoCloseable {

    private static final long SCHEDULER_SHUTDOWN_TIMEOUT_MS = 2000L;

    private final SegmentStore store;
    private final BaseIdProperties properties;
    private final SnowflakeFallbackGenerator sharedFallback;
    private final Executor sharedPreloadExecutor;
    private final boolean ownsPreloadExecutor;
    private final ScheduledExecutorService sharedRecoverScheduler;
    private final boolean ownsRecoverScheduler;
    private final Map<String, BaseIdProperties.BizTagConfig> bizTagMeta;
    private final ConcurrentHashMap<String, LeafSegmentGenerator> generators = new ConcurrentHashMap<>();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public LeafIdGeneratorManager(SegmentStore store, BaseIdProperties properties) {
        this(store, properties, null, null);
    }

    public LeafIdGeneratorManager(
            SegmentStore store,
            BaseIdProperties properties,
            Executor sharedPreloadExecutor,
            ScheduledExecutorService sharedRecoverScheduler
    ) {
        this.store = store;
        this.properties = properties != null ? properties : new BaseIdProperties();

        BaseIdProperties.ObfuscationProperties obf = this.properties.getObfuscation();
        if (obf != null && obf.isEnabled()) {
            if (obf.getSecret() == null || obf.getSecret().isBlank()) {
                throw new IllegalArgumentException(
                        "已开启 Feistel ID 混淆（base.id.obfuscation.enabled=true），必须配置非空 base.id.obfuscation.secret");
            }
            // 启动阶段提前校验位宽合法性，避免首次发号才暴露配置错误
            FeistelCipher.create(obf.getSecret(), "__validate__", obf.getBits());
        }

        BaseIdProperties.SnowflakeProperties sf = this.properties.getSnowflake() != null
                ? this.properties.getSnowflake()
                : new BaseIdProperties.SnowflakeProperties();
        this.sharedFallback = new SnowflakeFallbackGenerator(sf.getWorkerId(), sf.getEpochMillis());

        if (sharedPreloadExecutor != null) {
            this.sharedPreloadExecutor = sharedPreloadExecutor;
            this.ownsPreloadExecutor = false;
        } else {
            this.sharedPreloadExecutor = LeafSegmentGenerator.createDefaultPreloadExecutor("id-preload-");
            this.ownsPreloadExecutor = true;
        }
        if (sharedRecoverScheduler != null) {
            this.sharedRecoverScheduler = sharedRecoverScheduler;
            this.ownsRecoverScheduler = false;
        } else {
            this.sharedRecoverScheduler = LeafSegmentGenerator.createDefaultRecoverScheduler("id-recover-scheduler");
            this.ownsRecoverScheduler = true;
        }

        Map<String, BaseIdProperties.BizTagConfig> metaMap = new HashMap<>();
        if (this.properties.getBizTags() != null) {
            for (BaseIdProperties.BizTagConfig item : this.properties.getBizTags()) {
                if (item == null || item.getBizTag() == null || item.getBizTag().isBlank()) {
                    continue;
                }
                String tag = item.getBizTag().trim();
                if (metaMap.putIfAbsent(tag, item) != null) {
                    throw new IllegalArgumentException("存在重复的 biz_tag 预热配置: " + tag);
                }
            }
        }
        this.bizTagMeta = Collections.unmodifiableMap(metaMap);
    }

    /**
     * 容器就绪阶段触发异步预热，避免在 Bean 构造期执行数据库 I/O 阻塞服务启动。
     */
    @Override
    public void start() {
        if (closed.get() || !running.compareAndSet(false, true)) {
            return;
        }
        if (bizTagMeta.isEmpty()) {
            return;
        }
        for (String tag : bizTagMeta.keySet()) {
            try {
                sharedPreloadExecutor.execute(() -> warmupBizTag(tag));
            } catch (Exception ex) {
                log.warn("[id] 提交 biz_tag={} 启动预热任务失败，将在首次取号时懒加载: {}", tag, ex.getMessage());
            }
        }
    }

    @Override
    public void stop() {
        running.set(false);
        close();
    }

    @Override
    public void stop(Runnable callback) {
        try {
            stop();
        } finally {
            callback.run();
        }
    }

    @Override
    public boolean isRunning() {
        return running.get() && !closed.get();
    }

    @Override
    public boolean isAutoStartup() {
        return true;
    }

    @Override
    public int getPhase() {
        return SmartLifecycle.DEFAULT_PHASE - 1024;
    }

    @Override
    public void destroy() {
        close();
    }

    private void warmupBizTag(String tag) {
        if (closed.get()) {
            return;
        }
        try {
            getOrCreateGenerator(tag);
        } catch (Exception ex) {
            if (!closed.get()) {
                log.warn("[id] biz_tag={} 启动预热异常，将在首次取号时重试: {}", tag, ex.getMessage());
            }
        }
    }

    @Override
    public long nextId(String bizTag) {
        if (closed.get()) {
            throw new IllegalStateException("发号管理器已关闭");
        }
        String normalized = normalizeTag(bizTag);
        long id = getOrCreateGenerator(normalized).nextId();
        if (id <= 0L) {
            throw new IllegalStateException("生成的 ID 必须为正整数 (biz_tag=" + normalized + ", id=" + id + ")");
        }
        return id;
    }

    @Override
    public List<Long> nextIds(String bizTag, int count) {
        if (count <= 0) {
            return Collections.emptyList();
        }
        if (closed.get()) {
            throw new IllegalStateException("发号管理器已关闭");
        }
        String normalized = normalizeTag(bizTag);
        List<Long> ids = getOrCreateGenerator(normalized).nextIds(count);
        for (Long id : ids) {
            if (id == null || id <= 0L) {
                throw new IllegalStateException("批量生成的 ID 必须为正整数 (biz_tag=" + normalized + ", id=" + id + ")");
            }
        }
        return ids;
    }

    @Override
    public boolean isDegraded(String bizTag) {
        if (bizTag == null || bizTag.isBlank()) {
            return false;
        }
        LeafSegmentGenerator gen = generators.get(bizTag.trim());
        return gen != null && gen.isDegraded();
    }

    @Override
    public Map<String, GeneratorStats> stats() {
        Map<String, GeneratorStats> snapshot = new HashMap<>(generators.size());
        generators.forEach((tag, gen) -> snapshot.put(tag, gen.stats()));
        return Collections.unmodifiableMap(snapshot);
    }

    public long getSnowflakeWorkerId() {
        return sharedFallback.getWorkerId();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        running.set(false);
        for (LeafSegmentGenerator gen : generators.values()) {
            gen.close();
        }
        generators.clear();

        if (ownsRecoverScheduler) {
            sharedRecoverScheduler.shutdown();
            try {
                if (!sharedRecoverScheduler.awaitTermination(SCHEDULER_SHUTDOWN_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                    sharedRecoverScheduler.shutdownNow();
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                sharedRecoverScheduler.shutdownNow();
            }
        }
        if (ownsPreloadExecutor && sharedPreloadExecutor instanceof SimpleAsyncTaskExecutor asyncExecutor) {
            asyncExecutor.close();
        } else if (ownsPreloadExecutor && sharedPreloadExecutor instanceof AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (Exception ex) {
                log.warn("[id] 关闭共享预取执行器异常: {}", ex.getMessage());
            }
        }
    }

    ScheduledExecutorService getSharedRecoverScheduler() {
        return sharedRecoverScheduler;
    }

    LeafSegmentGenerator getGeneratorForTest(String bizTag) {
        return generators.get(normalizeTag(bizTag));
    }

    private static String normalizeTag(String bizTag) {
        if (bizTag == null || bizTag.isBlank()) {
            throw new IllegalArgumentException("biz_tag 不能为空");
        }
        return bizTag.trim();
    }

    private LeafSegmentGenerator getOrCreateGenerator(String normalizedTag) {
        if (closed.get()) {
            throw new IllegalStateException("发号管理器已关闭");
        }
        LeafSegmentGenerator generator = generators.computeIfAbsent(normalizedTag, tag -> {
            if (closed.get()) {
                return null;
            }
            BaseIdProperties.BizTagConfig meta = bizTagMeta.get(tag);
            BaseIdProperties.ObfuscationProperties obf = properties.getObfuscation();
            BaseIdProperties.DynamicStepProperties dyn = properties.getDynamicStep() != null
                    ? properties.getDynamicStep()
                    : new BaseIdProperties.DynamicStepProperties();

            long step = (meta != null && meta.getStep() > 1L) ? meta.getStep() : properties.getDefaultStep();
            long minStep = (meta != null && meta.getMinStep() > 1L)
                    ? meta.getMinStep()
                    : Math.min(step, dyn.getMinStep() > 1L ? dyn.getMinStep() : step);
            long maxStep = (meta != null && meta.getMaxStep() >= minStep)
                    ? meta.getMaxStep()
                    : Math.max(step, dyn.getMaxStep());
            String desc = (meta != null && meta.getDescription() != null) ? meta.getDescription() : "";
            FeistelCipher cipher = (obf != null && obf.isEnabled())
                    ? FeistelCipher.create(obf.getSecret(), tag, obf.getBits())
                    : null;

            LeafSegmentGenerator.Options opts = new LeafSegmentGenerator.Options(
                    step,
                    desc,
                    properties.getPreloadThreshold(),
                    properties.getSwitchWaitTimeoutMs(),
                    properties.getRecoverIntervalMs(),
                    properties.getLoadMaxRetries(),
                    LeafSegmentGenerator.DEFAULT_LOAD_RETRY_BASE_DELAY_MS,
                    LeafSegmentGenerator.DEFAULT_PRELOAD_COOLDOWN_MS,
                    cipher,
                    dyn.isEnabled(),
                    minStep,
                    maxStep,
                    dyn.getExpandThresholdMs(),
                    dyn.getShrinkThresholdMs(),
                    sharedFallback
            );
            return new LeafSegmentGenerator(tag, store, opts, sharedPreloadExecutor, sharedRecoverScheduler);
        });
        if (generator == null || closed.get()) {
            if (generator != null) {
                generators.remove(normalizedTag, generator);
                generator.close();
            }
            throw new IllegalStateException("发号管理器已关闭");
        }
        return generator;
    }
}
