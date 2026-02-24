package io.github.kuebyte.base.redis;

import lombok.extern.slf4j.Slf4j;
import org.redisson.api.BatchOptions;
import org.redisson.api.BatchResult;
import org.redisson.api.RBatch;
import org.redisson.api.RFuture;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * 基于 Redisson {@link RBatch} 的 Pipeline 批量读写封装，统一使用 {@link StringCodec#INSTANCE} 以纯 UTF-8 字符串协议读写 Redis 键。
 */
@Slf4j
public class RedisBatchHelper {

    private final RedissonClient redissonClient;

    public RedisBatchHelper(RedissonClient redissonClient) {
        if (redissonClient == null) {
            throw new IllegalArgumentException("redis: redissonClient 不能为空");
        }
        this.redissonClient = redissonClient;
    }

    /**
     * 使用默认 BatchOptions 执行自定义 Pipeline 批量命令。
     */
    public BatchResult<?> execute(Consumer<RBatch> batchBuilder) {
        return execute(BatchOptions.defaults(), batchBuilder);
    }

    /**
     * 使用指定 BatchOptions 执行自定义 Pipeline 批量命令。
     */
    public BatchResult<?> execute(BatchOptions options, Consumer<RBatch> batchBuilder) {
        if (batchBuilder == null) {
            throw new IllegalArgumentException("redis: batchBuilder 不能为空");
        }
        RBatch batch = redissonClient.createBatch(options != null ? options : BatchOptions.defaults());
        batchBuilder.accept(batch);
        return batch.execute();
    }

    /**
     * Pipeline 批量读取多个 String 键的值（不存在的键不出现在返回 Map 中）。
     */
    public Map<String, String> batchGetStrings(Collection<String> keys) {
        if (keys == null || keys.isEmpty()) {
            return Collections.emptyMap();
        }
        List<String> orderedKeys = new ArrayList<>(keys.size());
        for (String key : keys) {
            if (key != null && !key.isBlank()) {
                orderedKeys.add(key);
            }
        }
        if (orderedKeys.isEmpty()) {
            return Collections.emptyMap();
        }

        RBatch batch = redissonClient.createBatch(BatchOptions.defaults());
        List<RFuture<String>> futures = new ArrayList<>(orderedKeys.size());
        for (String key : orderedKeys) {
            futures.add(batch.<String>getBucket(key, StringCodec.INSTANCE).getAsync());
        }
        batch.execute();

        Map<String, String> result = new LinkedHashMap<>(orderedKeys.size());
        for (int i = 0; i < orderedKeys.size(); i++) {
            String key = orderedKeys.get(i);
            String value = extractFutureResult(futures.get(i), "batchGetStrings", key);
            if (value != null) {
                result.put(key, value);
            }
        }
        return result;
    }

    /**
     * Pipeline 批量写入多个 String 键值对，可选统一 TTL。
     */
    public void batchSetStrings(Map<String, String> entries, Duration ttl) {
        if (entries == null || entries.isEmpty()) {
            return;
        }
        RBatch batch = redissonClient.createBatch(BatchOptions.defaults());
        boolean hasTtl = ttl != null && !ttl.isNegative() && !ttl.isZero();
        List<String> writtenKeys = new ArrayList<>(entries.size());
        List<RFuture<Void>> futures = new ArrayList<>(entries.size());
        for (Map.Entry<String, String> entry : entries.entrySet()) {
            String key = entry.getKey();
            String val = entry.getValue();
            if (key == null || key.isBlank() || val == null) {
                continue;
            }
            writtenKeys.add(key);
            if (hasTtl) {
                futures.add(batch.<String>getBucket(key, StringCodec.INSTANCE).setAsync(val, ttl));
            } else {
                futures.add(batch.<String>getBucket(key, StringCodec.INSTANCE).setAsync(val));
            }
        }
        if (writtenKeys.isEmpty()) {
            return;
        }
        batch.execute();
        for (int i = 0; i < writtenKeys.size(); i++) {
            extractFutureResult(futures.get(i), "batchSetStrings", writtenKeys.get(i));
        }
    }

    /**
     * Pipeline 批量读取多个 Hash 键的全部字段与值（适合业务详情 Hash 批量回填）。
     */
    public Map<String, Map<String, String>> batchGetHashes(Collection<String> keys) {
        if (keys == null || keys.isEmpty()) {
            return Collections.emptyMap();
        }
        List<String> orderedKeys = new ArrayList<>(keys.size());
        for (String key : keys) {
            if (key != null && !key.isBlank()) {
                orderedKeys.add(key);
            }
        }
        if (orderedKeys.isEmpty()) {
            return Collections.emptyMap();
        }

        RBatch batch = redissonClient.createBatch(BatchOptions.defaults());
        List<RFuture<Map<String, String>>> futures = new ArrayList<>(orderedKeys.size());
        for (String key : orderedKeys) {
            futures.add(batch.<String, String>getMap(key, StringCodec.INSTANCE).readAllMapAsync());
        }
        batch.execute();

        Map<String, Map<String, String>> result = new LinkedHashMap<>(orderedKeys.size());
        for (int i = 0; i < orderedKeys.size(); i++) {
            String key = orderedKeys.get(i);
            Map<String, String> hash = extractFutureResult(futures.get(i), "batchGetHashes", key);
            if (hash != null && !hash.isEmpty()) {
                result.put(key, hash);
            }
        }
        return result;
    }

    /**
     * Pipeline 批量删除指定键集合，返回成功删除的键总数。
     */
    public long batchDelete(Collection<String> keys) {
        if (keys == null || keys.isEmpty()) {
            return 0L;
        }
        String[] validKeys = keys.stream()
                .filter(k -> k != null && !k.isBlank())
                .toArray(String[]::new);
        if (validKeys.length == 0) {
            return 0L;
        }
        RBatch batch = redissonClient.createBatch(BatchOptions.defaults());
        RFuture<Long> future = batch.getKeys().deleteAsync(validKeys);
        batch.execute();
        Long deleted = extractFutureResult(future, "batchDelete", "keys(" + validKeys.length + ")");
        return deleted != null ? deleted : 0L;
    }

    /**
     * 校验 Pipeline 子任务执行状态后再提取结果，避免未判 {@link RFuture#isSuccess()} 导致失败命令静默返回 null。
     */
    private static <T> T extractFutureResult(RFuture<T> future, String operation, String target) {
        if (future == null) {
            throw new IllegalStateException("redis: Pipeline 子任务 Future 为空, op=" + operation + ", target=" + target);
        }
        if (!future.isSuccess()) {
            Throwable cause = future.cause();
            log.warn("Redis Pipeline 子命令执行失败: op={}, target={}", operation, target, cause);
            if (cause instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            throw new IllegalStateException(
                    "redis: Pipeline 子命令执行失败, op=" + operation + ", target=" + target
                            + (cause != null && cause.getMessage() != null ? ", cause=" + cause.getMessage() : ""),
                    cause
            );
        }
        return future.getNow();
    }
}
