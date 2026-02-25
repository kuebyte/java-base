package io.github.kuebyte.base.redis;

import org.junit.jupiter.api.Test;
import org.redisson.api.RBatch;
import org.redisson.api.RFuture;
import org.redisson.api.RScript;
import org.redisson.api.RScriptAsync;
import org.redisson.api.RedissonClient;
import org.redisson.client.RedisException;
import org.redisson.client.codec.StringCodec;
import org.redisson.misc.CompletableFutureWrapper;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 验证 {@link LuaScriptExecutor} 的外置脚本加载、SHA1 缓存、同步/异步 NOSCRIPT 自动重载重试与 Pipeline 批执行能力。
 */
class LuaScriptExecutorTest {

    @Test
    void shouldLoadExternalScriptCacheShaAndNormalizePathVariants() {
        RedissonClient client = mock(RedissonClient.class);
        RScript script = mock(RScript.class);
        when(client.getScript(StringCodec.INSTANCE)).thenReturn(script);
        when(script.scriptLoad(anyString())).thenReturn("sha1-fixed-001");

        LuaScriptExecutor executor = new LuaScriptExecutor(client);

        String sha1 = executor.getOrLoadSha("lua/rate_limit_fixed_window.lua");
        String sha2 = executor.getOrLoadSha("/lua/rate_limit_fixed_window.lua");
        String sha3 = executor.getOrLoadSha("classpath:lua/rate_limit_fixed_window.lua");
        String sha4 = executor.getOrLoadSha("classpath:/lua/rate_limit_fixed_window.lua");

        assertThat(sha1).isEqualTo("sha1-fixed-001");
        assertThat(sha2).isEqualTo("sha1-fixed-001");
        assertThat(sha3).isEqualTo("sha1-fixed-001");
        assertThat(sha4).isEqualTo("sha1-fixed-001");
        assertThat(executor.getScriptContent("lua/rate_limit_fixed_window.lua")).contains("KEYS[1]");
        // 不同写法归一化为同一缓存键，仅触发一次 scriptLoad
        verify(script, times(1)).scriptLoad(anyString());
    }

    @Test
    void syncEvalShaShouldReloadAndRetryOnceOnNoScript() {
        RedissonClient client = mock(RedissonClient.class);
        RScript script = mock(RScript.class);
        when(client.getScript(StringCodec.INSTANCE)).thenReturn(script);
        when(script.scriptLoad(anyString()))
                .thenReturn("sha-old-1")
                .thenReturn("sha-new-2");

        when(script.evalSha(
                eq(RScript.Mode.READ_WRITE),
                eq("sha-old-1"),
                eq(RScript.ReturnType.MULTI),
                anyList(),
                eq("10"),
                eq("60000")
        )).thenThrow(new RedisException("NOSCRIPT No matching script. Please use EVAL."));

        when(script.evalSha(
                eq(RScript.Mode.READ_WRITE),
                eq("sha-new-2"),
                eq(RScript.ReturnType.MULTI),
                anyList(),
                eq("10"),
                eq("60000")
        )).thenReturn(List.of(1L, 1L, 60_000L));

        LuaScriptExecutor executor = new LuaScriptExecutor(client);
        List<Object> result = executor.evalSha(
                RedisRateLimiter.FIXED_WINDOW_SCRIPT,
                RScript.ReturnType.MULTI,
                List.of("rl:key:1"),
                "10",
                "60000"
        );

        assertThat(result).containsExactly(1L, 1L, 60_000L);
        // 首次加载 + NOSCRIPT 重载共 2 次
        verify(script, times(2)).scriptLoad(anyString());
        // 缓存已刷新为新 SHA1，后续调用直接命中 sha-new-2
        assertThat(executor.getOrLoadSha(RedisRateLimiter.FIXED_WINDOW_SCRIPT)).isEqualTo("sha-new-2");
        verify(script, times(2)).scriptLoad(anyString());
    }

    @Test
    void syncEvalShaShouldNotRetryOnNonNoScriptException() {
        RedissonClient client = mock(RedissonClient.class);
        RScript script = mock(RScript.class);
        when(client.getScript(StringCodec.INSTANCE)).thenReturn(script);
        when(script.scriptLoad(anyString())).thenReturn("sha-1");
        when(script.evalSha(
                eq(RScript.Mode.READ_WRITE),
                eq("sha-1"),
                eq(RScript.ReturnType.INTEGER),
                anyList(),
                eq("arg1")
        )).thenThrow(new RedisException("WRONGTYPE Operation against a key holding the wrong kind of value"));

        LuaScriptExecutor executor = new LuaScriptExecutor(client);
        assertThatThrownBy(() -> executor.evalSha(
                RedisRateLimiter.FIXED_WINDOW_SCRIPT,
                RScript.ReturnType.INTEGER,
                List.of("k1"),
                "arg1"
        )).isInstanceOf(RedisException.class).hasMessageContaining("WRONGTYPE");

        verify(script, times(1)).scriptLoad(anyString());
    }

    @Test
    void asyncEvalShaShouldReloadAndRetryOnceOnNoScript() {
        RedissonClient client = mock(RedissonClient.class);
        RScript script = mock(RScript.class);
        when(client.getScript(StringCodec.INSTANCE)).thenReturn(script);

        when(script.scriptLoadAsync(anyString()))
                .thenReturn(new CompletableFutureWrapper<>("sha-async-old"))
                .thenReturn(new CompletableFutureWrapper<>("sha-async-new"));

        CompletableFuture<Long> failedNoScript = CompletableFuture.failedFuture(
                new RedisException("NOSCRIPT No matching script. Please use EVAL."));
        when(script.<Long>evalShaAsync(
                eq(RScript.Mode.READ_WRITE),
                eq("sha-async-old"),
                eq(RScript.ReturnType.INTEGER),
                anyList(),
                eq("5")
        )).thenReturn(new CompletableFutureWrapper<>(failedNoScript));

        when(script.<Long>evalShaAsync(
                eq(RScript.Mode.READ_WRITE),
                eq("sha-async-new"),
                eq(RScript.ReturnType.INTEGER),
                anyList(),
                eq("5")
        )).thenReturn(new CompletableFutureWrapper<>(42L));

        LuaScriptExecutor executor = new LuaScriptExecutor(client);
        Long res = executor.<Long>evalShaAsync(
                RedisRateLimiter.SLIDING_WINDOW_SCRIPT,
                RScript.ReturnType.INTEGER,
                List.of("freq:key:1"),
                "5"
        ).join();

        assertThat(res).isEqualTo(42L);
        verify(script, times(2)).scriptLoadAsync(anyString());
        assertThat(executor.getOrLoadSha(RedisRateLimiter.SLIDING_WINDOW_SCRIPT)).isEqualTo("sha-async-new");
    }

    @Test
    void asyncEvalShaShouldPropagateNonNoScriptErrorWithoutRetry() {
        RedissonClient client = mock(RedissonClient.class);
        RScript script = mock(RScript.class);
        when(client.getScript(StringCodec.INSTANCE)).thenReturn(script);

        when(script.scriptLoadAsync(anyString()))
                .thenReturn(new CompletableFutureWrapper<>("sha-async-1"));

        CompletableFuture<Long> failedOther = CompletableFuture.failedFuture(
                new RedisException("BUSY Redis is busy running a script"));
        when(script.<Long>evalShaAsync(
                eq(RScript.Mode.READ_WRITE),
                eq("sha-async-1"),
                eq(RScript.ReturnType.INTEGER),
                anyList()
        )).thenReturn(new CompletableFutureWrapper<>(failedOther));

        LuaScriptExecutor executor = new LuaScriptExecutor(client);
        assertThatThrownBy(() -> executor.<Long>evalShaAsync(
                RedisRateLimiter.FIXED_WINDOW_SCRIPT,
                RScript.ReturnType.INTEGER,
                List.of("k1")
        ).join())
                .isInstanceOf(CompletionException.class)
                .hasCauseInstanceOf(RedisException.class);

        verify(script, times(1)).scriptLoadAsync(anyString());
    }

    @Test
    void evalShaInBatchShouldLoadShaAndDelegateToBatchScriptWithStringCodec() {
        RedissonClient client = mock(RedissonClient.class);
        RScript script = mock(RScript.class);
        RBatch batch = mock(RBatch.class);
        RScriptAsync batchScript = mock(RScriptAsync.class);
        RFuture<Long> expectedFuture = new CompletableFutureWrapper<>(1L);

        when(client.getScript(StringCodec.INSTANCE)).thenReturn(script);
        when(script.scriptLoad(anyString())).thenReturn("sha-batch-1");
        when(batch.getScript(StringCodec.INSTANCE)).thenReturn(batchScript);
        when(batchScript.<Long>evalShaAsync(
                eq(RScript.Mode.READ_WRITE),
                eq("sha-batch-1"),
                eq(RScript.ReturnType.INTEGER),
                anyList(),
                eq("100"),
                eq("60000")
        )).thenReturn(expectedFuture);

        LuaScriptExecutor executor = new LuaScriptExecutor(client);
        RFuture<Long> future = executor.evalShaInBatch(
                batch,
                RedisRateLimiter.FIXED_WINDOW_SCRIPT,
                RScript.Mode.READ_WRITE,
                RScript.ReturnType.INTEGER,
                List.of("batch:key:1"),
                "100",
                "60000"
        );

        assertThat((Object) future).isSameAs(expectedFuture);
        verify(script, times(1)).scriptLoad(anyString());
    }

    @Test
    void shouldFailFastWhenExternalLuaScriptDoesNotExist() {
        RedissonClient client = mock(RedissonClient.class);
        LuaScriptExecutor executor = new LuaScriptExecutor(client);

        assertThatThrownBy(() -> executor.getOrLoadSha("lua/not_exists.lua"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("未找到外置 Lua 脚本资源");
    }
}
