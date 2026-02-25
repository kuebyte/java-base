package io.github.kuebyte.base.redis;

import org.junit.jupiter.api.Test;
import org.redisson.api.RBatch;
import org.redisson.api.RBucketAsync;
import org.redisson.api.RFuture;
import org.redisson.api.RKeysAsync;
import org.redisson.api.RLock;
import org.redisson.api.RMapAsync;
import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;
import org.redisson.client.RedisException;
import org.redisson.client.codec.StringCodec;
import org.redisson.config.Config;

import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 验证纯 Redisson 方案：无 Lettuce/Jedis 依赖、StringCodec 强制生效、分布式锁、外置 Lua evalSha 限流与 Pipeline 批量读写及失败校验。
 */
class BaseRedisTest {

    @Test
    void classpathMustNotContainLettuceOrJedis() {
        assertThatThrownBy(() -> Class.forName("io.lettuce.core.RedisClient"))
                .isInstanceOf(ClassNotFoundException.class);
        assertThatThrownBy(() -> Class.forName("redis.clients.jedis.Jedis"))
                .isInstanceOf(ClassNotFoundException.class);
    }

    @Test
    void redissonConfigFactoryShouldEnforceStringCodecAndNormalizeEmptyCredentials() {
        Config config = new Config();
        config.useSingleServer()
                .setAddress("redis://127.0.0.1:6379")
                .setPassword("")
                .setUsername("   ");

        BaseRedisProperties redisProps = new BaseRedisProperties();
        redisProps.setConnectionPoolSize(16);
        redisProps.setConnectionMinimumIdleSize(24); // 大于 poolSize 时应被钳制
        redisProps.setIdleConnectionTimeoutMs(12_000);
        redisProps.setRetryAttempts(2);
        redisProps.setRetryIntervalMs(800);
        redisProps.setLockWatchdogTimeoutMs(20_000L);

        RedissonConfigFactory.enforceCodecAndDefaults(config, redisProps);

        assertThat(config.getCodec()).isSameAs(StringCodec.INSTANCE);
        assertThat(config.getLockWatchdogTimeout()).isEqualTo(20_000L);
        assertThat(config.useSingleServer().getPassword()).isNull();
        assertThat(config.useSingleServer().getUsername()).isNull();
        assertThat(config.useSingleServer().getConnectionPoolSize()).isEqualTo(16);
        assertThat(config.useSingleServer().getConnectionMinimumIdleSize()).isEqualTo(16);
        assertThat(config.useSingleServer().getIdleConnectionTimeout()).isEqualTo(12_000);
        assertThat(config.useSingleServer().getRetryAttempts()).isEqualTo(2);
        assertThat(config.useSingleServer().getRetryInterval()).isEqualTo(800);
    }

    @Test
    void distributedLockHelperShouldSupportWatchdogAndLeaseModes() throws Exception {
        RedissonClient client = mock(RedissonClient.class);
        RLock lock = mock(RLock.class);
        when(client.getLock("lock:item:1")).thenReturn(lock);
        when(lock.tryLock(500L, -1L, TimeUnit.MILLISECONDS)).thenReturn(true);
        when(lock.tryLock(200L, 5000L, TimeUnit.MILLISECONDS)).thenReturn(true);
        when(lock.isHeldByCurrentThread()).thenReturn(true);

        DistributedLockHelper helper = new DistributedLockHelper(client);

        Optional<String> watchdogRes = helper.executeWithWatchdogLock(
                "lock:item:1", 500L, TimeUnit.MILLISECONDS, () -> "ok-watchdog");
        assertThat(watchdogRes).contains("ok-watchdog");
        verify(lock).tryLock(500L, -1L, TimeUnit.MILLISECONDS);

        Optional<String> leaseRes = helper.executeWithLeaseLock(
                "lock:item:1", 200L, 5000L, TimeUnit.MILLISECONDS, () -> "ok-lease");
        assertThat(leaseRes).contains("ok-lease");
        verify(lock).tryLock(200L, 5000L, TimeUnit.MILLISECONDS);
    }

    @Test
    void redisRateLimiterShouldExecuteExternalLuaScriptsViaEvalShaAndUniqueMember() {
        RedissonClient client = mock(RedissonClient.class);
        RScript script = mock(RScript.class);
        when(client.getScript(StringCodec.INSTANCE)).thenReturn(script);
        when(script.scriptLoad(anyString()))
                .thenReturn("sha-fixed-window-001")
                .thenReturn("sha-sliding-window-002");

        when(script.evalSha(
                eq(RScript.Mode.READ_WRITE),
                eq("sha-fixed-window-001"),
                eq(RScript.ReturnType.MULTI),
                anyList(),
                anyString(),
                anyString()
        )).thenReturn(List.of(1L, 3L, 59_000L));

        when(script.evalSha(
                eq(RScript.Mode.READ_WRITE),
                eq("sha-sliding-window-002"),
                eq(RScript.ReturnType.MULTI),
                anyList(),
                anyString(),
                anyString(),
                anyString(),
                anyString()
        )).thenReturn(List.of(0L, 10L, 4_200L));

        LuaScriptExecutor executor = new LuaScriptExecutor(client);
        RedisRateLimiter limiter = new RedisRateLimiter(executor);

        RateLimitResult fixed = limiter.tryAcquireFixedWindow("rl:comment:1001", 10L, Duration.ofMinutes(1));
        assertThat(fixed.allowed()).isTrue();
        assertThat(fixed.currentCount()).isEqualTo(3L);
        assertThat(fixed.remaining()).isEqualTo(7L);
        assertThat(fixed.retryAfterMs()).isEqualTo(0L);

        RateLimitResult sliding = limiter.tryAcquireSlidingWindow("rl:like:1001", 10L, Duration.ofMinutes(1));
        assertThat(sliding.allowed()).isFalse();
        assertThat(sliding.currentCount()).isEqualTo(10L);
        assertThat(sliding.remaining()).isEqualTo(0L);
        assertThat(sliding.retryAfterMs()).isEqualTo(4_200L);

        // 确保绝不退化为 eval 源码直调
        verify(script, never()).eval(any(), anyString(), any(), anyList(), any());

        // 验证滑动窗口成员生成在同毫秒下具备高唯一性
        Set<String> members = new HashSet<>();
        for (int i = 0; i < 1_000; i++) {
            members.add(RedisRateLimiter.nextSlidingWindowMember(1_700_000_000_000L));
        }
        assertThat(members).hasSize(1_000);
    }

    @Test
    @SuppressWarnings("unchecked")
    void redisBatchHelperShouldReadStringsHashesAndDeleteWhenFuturesSucceed() {
        RedissonClient client = mock(RedissonClient.class);
        RBatch batch = mock(RBatch.class);
        when(client.createBatch(any())).thenReturn(batch);

        RBucketAsync<String> b1 = mock(RBucketAsync.class);
        RBucketAsync<String> b2 = mock(RBucketAsync.class);
        RFuture<String> f1 = mock(RFuture.class);
        RFuture<String> f2 = mock(RFuture.class);
        when(f1.isSuccess()).thenReturn(true);
        when(f1.getNow()).thenReturn("val-1");
        when(f2.isSuccess()).thenReturn(true);
        when(f2.getNow()).thenReturn(null);
        when(b1.getAsync()).thenReturn(f1);
        when(b2.getAsync()).thenReturn(f2);
        when(batch.<String>getBucket("k1", StringCodec.INSTANCE)).thenReturn(b1);
        when(batch.<String>getBucket("k2", StringCodec.INSTANCE)).thenReturn(b2);

        RedisBatchHelper helper = new RedisBatchHelper(client);
        Map<String, String> values = helper.batchGetStrings(List.of("k1", "k2"));
        assertThat(values).containsExactly(Map.entry("k1", "val-1"));

        RMapAsync<String, String> h1 = mock(RMapAsync.class);
        RFuture<Map<String, String>> hf1 = mock(RFuture.class);
        when(hf1.isSuccess()).thenReturn(true);
        when(hf1.getNow()).thenReturn(Map.of("title", "hello"));
        when(h1.readAllMapAsync()).thenReturn(hf1);
        when(batch.<String, String>getMap("entity:detail:1", StringCodec.INSTANCE)).thenReturn(h1);

        Map<String, Map<String, String>> hashes = helper.batchGetHashes(List.of("entity:detail:1"));
        assertThat(hashes.get("entity:detail:1")).containsEntry("title", "hello");

        RKeysAsync keysAsync = mock(RKeysAsync.class);
        RFuture<Long> delFuture = mock(RFuture.class);
        when(delFuture.isSuccess()).thenReturn(true);
        when(delFuture.getNow()).thenReturn(2L);
        when(keysAsync.deleteAsync("k1", "k2")).thenReturn(delFuture);
        when(batch.getKeys()).thenReturn(keysAsync);

        assertThat(helper.batchDelete(List.of("k1", "k2"))).isEqualTo(2L);
    }

    @Test
    @SuppressWarnings("unchecked")
    void redisBatchHelperShouldFailFastInsteadOfReturningNullWhenPipelineFutureFails() {
        RedissonClient client = mock(RedissonClient.class);
        RBatch batch = mock(RBatch.class);
        when(client.createBatch(any())).thenReturn(batch);

        // 1. batchGetStrings 子任务失败时必须抛异常而非静默丢弃
        RBucketAsync<String> failedBucket = mock(RBucketAsync.class);
        RFuture<String> failedGet = mock(RFuture.class);
        when(failedGet.isSuccess()).thenReturn(false);
        when(failedGet.cause()).thenReturn(new RedisException("WRONGTYPE Operation against a key"));
        when(failedBucket.getAsync()).thenReturn(failedGet);
        when(batch.<String>getBucket("bad-key", StringCodec.INSTANCE)).thenReturn(failedBucket);

        RedisBatchHelper helper = new RedisBatchHelper(client);
        assertThatThrownBy(() -> helper.batchGetStrings(List.of("bad-key")))
                .isInstanceOf(RedisException.class)
                .hasMessageContaining("WRONGTYPE");

        // 2. batchGetHashes 子任务失败（受检异常 cause）包装为 IllegalStateException
        RMapAsync<String, String> failedHash = mock(RMapAsync.class);
        RFuture<Map<String, String>> failedHashFuture = mock(RFuture.class);
        when(failedHashFuture.isSuccess()).thenReturn(false);
        when(failedHashFuture.cause()).thenReturn(new Exception("timeout"));
        when(failedHash.readAllMapAsync()).thenReturn(failedHashFuture);
        when(batch.<String, String>getMap("bad-hash", StringCodec.INSTANCE)).thenReturn(failedHash);

        assertThatThrownBy(() -> helper.batchGetHashes(List.of("bad-hash")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("batchGetHashes")
                .hasMessageContaining("timeout");

        // 3. batchDelete 子任务失败
        RKeysAsync keysAsync = mock(RKeysAsync.class);
        RFuture<Long> failedDel = mock(RFuture.class);
        when(failedDel.isSuccess()).thenReturn(false);
        when(failedDel.cause()).thenReturn(new RedisException("READONLY You can't write"));
        when(keysAsync.deleteAsync("k1")).thenReturn(failedDel);
        when(batch.getKeys()).thenReturn(keysAsync);

        assertThatThrownBy(() -> helper.batchDelete(List.of("k1")))
                .isInstanceOf(RedisException.class)
                .hasMessageContaining("READONLY");

        // 4. batchSetStrings 子任务失败
        RBucketAsync<String> setBucket = mock(RBucketAsync.class);
        RFuture<Void> failedSet = mock(RFuture.class);
        when(failedSet.isSuccess()).thenReturn(false);
        when(failedSet.cause()).thenReturn(new RedisException("OOM command not allowed"));
        when(setBucket.setAsync("v1", Duration.ofSeconds(30))).thenReturn(failedSet);
        when(batch.<String>getBucket("k-set", StringCodec.INSTANCE)).thenReturn(setBucket);

        assertThatThrownBy(() -> helper.batchSetStrings(Map.of("k-set", "v1"), Duration.ofSeconds(30)))
                .isInstanceOf(RedisException.class)
                .hasMessageContaining("OOM");
    }
}
