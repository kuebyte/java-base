package io.github.kuebyte.base.id;

import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * 标准 61 位载荷加第 61 位降级标记位的高可用 Snowflake 降级发号器：
 * <ul>
 *     <li>默认纪元：2026-01-01 00:00:00 UTC（{@code 1767225600000L}），41 位毫秒时间戳可用 69.7 年（至 2095 年）；</li>
 *     <li>载荷位宽（61 位）：41 位毫秒偏移 + 10 位工作节点 ID（1024 节点）+ 10 位毫秒内序列号（1024/ms，单节点百万级 QPS）；</li>
 *     <li>正交隔离：降级 ID 在第 61 位写入标记（{@code 1L << 61}），严格落在 {@code (2^61, 2^62)}，
 *         与正常 60 位 Feistel / Leaf ID {@code [1, 2^60 - 1]} 在 63 位正整数空间内完全正交零碰撞。</li>
 * </ul>
 */
public final class SnowflakeFallbackGenerator {

    /**
     * 默认降级发号纪元（2026-01-01 00:00:00 UTC，毫秒）
     */
    public static final long DEFAULT_EPOCH = 1767225600000L;

    /**
     * 默认从环境变量读取显式工作节点 ID 的键名
     */
    public static final String WORKER_ID_ENV = "ID_WORKER_ID";

    public static final int TIMESTAMP_BITS = 41;
    public static final int WORKER_ID_BITS = 10;
    public static final int SEQUENCE_BITS = 10;

    public static final long MAX_WORKER_ID = (1L << WORKER_ID_BITS) - 1L;
    public static final long MAX_SEQUENCE = (1L << SEQUENCE_BITS) - 1L;

    private static final long TIMESTAMP_MASK = (1L << TIMESTAMP_BITS) - 1L;
    private static final int TIMESTAMP_SHIFT = WORKER_ID_BITS + SEQUENCE_BITS;
    private static final int WORKER_ID_SHIFT = SEQUENCE_BITS;

    /**
     * 降级 Snowflake ID 高位标记位（第 61 位，从 0 计），确保正整数且与正常 60 位号段空间完全正交
     */
    public static final int DEGRADED_ID_MARKER_BIT = 61;
    public static final long DEGRADED_ID_MARKER = 1L << DEGRADED_ID_MARKER_BIT;

    /**
     * 时钟回拨最大等待时长（毫秒），超时后沿用上次时间戳单调推进避免死等
     */
    private static final long MAX_CLOCK_BACKWARD_WAIT_MS = 500L;

    /**
     * 同毫秒序列号耗尽或时钟回拨时的单次锁外退避时长（纳秒）
     */
    private static final long WAIT_STEP_NANOS = TimeUnit.MILLISECONDS.toNanos(1L);

    private final long workerId;
    private final long epochMillis;
    private final LongSupplier clockMillis;
    private final ReentrantLock lock = new ReentrantLock();
    private long lastTimestamp;
    private long sequence;
    private final AtomicLong degradedCount = new AtomicLong(0L);

    public SnowflakeFallbackGenerator() {
        this(resolveDefaultWorkerId(null), DEFAULT_EPOCH, System::currentTimeMillis);
    }

    public SnowflakeFallbackGenerator(long workerId) {
        this(workerId, DEFAULT_EPOCH, System::currentTimeMillis);
    }

    public SnowflakeFallbackGenerator(Integer configuredWorkerId, long epochMillis) {
        this(resolveDefaultWorkerId(configuredWorkerId), epochMillis, System::currentTimeMillis);
    }

    SnowflakeFallbackGenerator(long workerId, long epochMillis, LongSupplier clockMillis) {
        if (workerId < 0L || workerId > MAX_WORKER_ID) {
            throw new IllegalArgumentException(
                    "Snowflake workerId 必须在 [0, " + MAX_WORKER_ID + "] 范围内，实际值: " + workerId);
        }
        this.workerId = workerId;
        this.epochMillis = epochMillis > 0L ? epochMillis : DEFAULT_EPOCH;
        this.clockMillis = clockMillis != null ? clockMillis : System::currentTimeMillis;
    }

    /**
     * 返回当前实例使用的工作节点 ID（[0, 1023]）。
     */
    public long getWorkerId() {
        return workerId;
    }

    /**
     * 返回当前实例使用的纪元毫秒时间戳。
     */
    public long getEpochMillis() {
        return epochMillis;
    }

    /**
     * 生成 61 位无标记正整数 Snowflake ID（严格小于 2^61）。
     * <p>
     * 采用 {@link ReentrantLock} 保护时间戳与序列号状态，并将毫秒切换及回拨退避移至锁外执行，
     * 避免在 JDK 21 虚拟线程环境下触发载体线程 Pinning。
     */
    public long generate() {
        long backwardStartNanos = 0L;
        while (true) {
            boolean needWait = false;
            lock.lock();
            try {
                long now = clockMillis.getAsLong();
                if (now == lastTimestamp) {
                    if (sequence >= MAX_SEQUENCE) {
                        needWait = true;
                    } else {
                        sequence++;
                    }
                } else if (now > lastTimestamp) {
                    lastTimestamp = now;
                    sequence = 0L;
                } else {
                    // 时钟回拨保护：短暂在锁外等待时钟追平，超时后沿用上次时间戳单调递推
                    if (backwardStartNanos == 0L) {
                        backwardStartNanos = System.nanoTime();
                    }
                    long elapsedMs = (System.nanoTime() - backwardStartNanos) / 1_000_000L;
                    if (elapsedMs < MAX_CLOCK_BACKWARD_WAIT_MS) {
                        needWait = true;
                    } else {
                        if (sequence >= MAX_SEQUENCE) {
                            lastTimestamp++;
                            sequence = 0L;
                        } else {
                            sequence++;
                        }
                        now = lastTimestamp;
                    }
                }

                if (!needWait) {
                    long timeOffset = Math.max(0L, now - epochMillis) & TIMESTAMP_MASK;
                    long id = (timeOffset << TIMESTAMP_SHIFT) | (workerId << WORKER_ID_SHIFT) | sequence;
                    if (id <= 0L) {
                        if (sequence >= MAX_SEQUENCE) {
                            lastTimestamp++;
                            sequence = 1L;
                        } else {
                            sequence++;
                        }
                        timeOffset = Math.max(0L, lastTimestamp - epochMillis) & TIMESTAMP_MASK;
                        id = (timeOffset << TIMESTAMP_SHIFT) | (workerId << WORKER_ID_SHIFT) | sequence;
                    }
                    return id;
                }
            } finally {
                lock.unlock();
            }

            awaitNextTickOutsideLock();
        }
    }

    /**
     * 生成携带第 61 位降级标记的 Snowflake ID，严格落在 (2^61, 2^62) 区间内。
     */
    public long generateDegraded() {
        long baseId = generate();
        degradedCount.incrementAndGet();
        return DEGRADED_ID_MARKER | baseId;
    }

    /**
     * 批量生成携带第 61 位降级标记的 Snowflake ID。
     */
    public List<Long> generateDegradedBatch(int count) {
        if (count <= 0) {
            return Collections.emptyList();
        }
        List<Long> ids = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            ids.add(generateDegraded());
        }
        return ids;
    }

    /**
     * 批量生成 61 位无标记正整数 Snowflake ID。
     */
    public List<Long> generateBatch(int count) {
        if (count <= 0) {
            return Collections.emptyList();
        }
        List<Long> ids = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            ids.add(generate());
        }
        return ids;
    }

    /**
     * 返回累计发放的降级 ID 总数。
     */
    public long getDegradedCount() {
        return degradedCount.get();
    }

    /**
     * 判断给定 ID 是否为携带第 61 位标记的 Snowflake 降级 ID。
     */
    public static boolean isDegradedId(long id) {
        return id > 0L && (id >>> DEGRADED_ID_MARKER_BIT) == 1L;
    }

    /**
     * 若 ID 带有降级标记位则剥离标记，否则原样返回。
     */
    public static long stripDegradedMarker(long id) {
        return isDegradedId(id) ? (id & ~DEGRADED_ID_MARKER) : id;
    }

    /**
     * 确定性解析工作节点 ID：显式配置 > 环境变量 ID_WORKER_ID > 主机名与网卡硬件地址哈希 > 安全随机数兜底。
     */
    public static long resolveDefaultWorkerId(Integer configuredWorkerId) {
        if (configuredWorkerId != null) {
            if (configuredWorkerId < 0 || configuredWorkerId > MAX_WORKER_ID) {
                throw new IllegalArgumentException(
                        "Snowflake workerId 必须在 [0, " + MAX_WORKER_ID + "] 范围内，实际值: " + configuredWorkerId);
            }
            return configuredWorkerId;
        }
        String envVal = System.getenv(WORKER_ID_ENV);
        if (envVal != null && !envVal.isBlank()) {
            try {
                long parsed = Long.parseLong(envVal.trim());
                if (parsed >= 0L && parsed <= MAX_WORKER_ID) {
                    return parsed;
                }
            } catch (NumberFormatException ignored) {
                // 环境变量格式无效时降级至主机指纹派生
            }
        }
        try {
            StringBuilder fingerprint = new StringBuilder();
            InetAddress localHost = InetAddress.getLocalHost();
            if (localHost != null) {
                fingerprint.append(localHost.getHostName()).append('|').append(localHost.getHostAddress());
            }
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            if (interfaces != null) {
                while (interfaces.hasMoreElements()) {
                    NetworkInterface ni = interfaces.nextElement();
                    if (ni.isLoopback() || ni.isVirtual() || !ni.isUp()) {
                        continue;
                    }
                    byte[] mac = ni.getHardwareAddress();
                    if (mac != null && mac.length > 0) {
                        for (byte b : mac) {
                            fingerprint.append(String.format("%02x", b));
                        }
                        break;
                    }
                }
            }
            if (!fingerprint.isEmpty()) {
                byte[] digest = MessageDigest.getInstance("SHA-256")
                        .digest(fingerprint.toString().getBytes(StandardCharsets.UTF_8));
                int raw = ((digest[0] & 0xFF) << 8) | (digest[1] & 0xFF);
                return raw & MAX_WORKER_ID;
            }
        } catch (Exception ignored) {
            // 容器隔离环境无网卡信息时回退安全随机节点号
        }
        return new SecureRandom().nextInt((int) MAX_WORKER_ID + 1);
    }

    private static void awaitNextTickOutsideLock() {
        if (Thread.currentThread().isInterrupted()) {
            Thread.onSpinWait();
            return;
        }
        LockSupport.parkNanos(WAIT_STEP_NANOS);
    }
}
