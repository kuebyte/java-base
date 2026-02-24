package io.github.kuebyte.base.redis;

import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RBatch;
import org.redisson.api.RFuture;
import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;

/**
 * 基于 Redisson + {@link StringCodec#INSTANCE} 的外置 Lua 脚本统一执行器：
 * <ul>
 *     <li>从 {@code classpath:lua/*.lua} 加载并缓存脚本源码；</li>
 *     <li>通过 {@code SCRIPT LOAD} 缓存 SHA1 摘要并优先使用 {@code EVALSHA} / {@code evalShaAsync} 执行；</li>
 *     <li>当 Redis 脚本缓存被清空触发 {@code NOSCRIPT} 异常时，自动重新加载脚本并重试一次；</li>
 *     <li>提供 {@link #getOrLoadSha(String)} 与 {@link #evalShaInBatch} 供 {@link RBatch} Pipeline 批量调用。</li>
 * </ul>
 */
@Slf4j
public class LuaScriptExecutor {

    private static final String CLASSPATH_PREFIX = "classpath:";
    private static final Object[] EMPTY_ARGS = new Object[0];

    private final RedissonClient redissonClient;
    private final ResourceLoader resourceLoader;
    private final ConcurrentHashMap<String, String> scriptContentCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> shaCache = new ConcurrentHashMap<>();

    public LuaScriptExecutor(RedissonClient redissonClient) {
        this(redissonClient, new DefaultResourceLoader(LuaScriptExecutor.class.getClassLoader()));
    }

    public LuaScriptExecutor(RedissonClient redissonClient, ResourceLoader resourceLoader) {
        if (redissonClient == null) {
            throw new IllegalArgumentException("redis: redissonClient 不能为空");
        }
        this.redissonClient = redissonClient;
        this.resourceLoader = resourceLoader != null
                ? resourceLoader
                : new DefaultResourceLoader(LuaScriptExecutor.class.getClassLoader());
    }

    /**
     * 获取外置 Lua 脚本的缓存 SHA1 摘要；若本地尚未缓存则自动向 Redis 执行 {@code SCRIPT LOAD} 并缓存。
     * <p>
     * 适用于 {@link RBatch} Pipeline 提前准备 SHA1 后批量调用 {@code evalShaAsync} 的场景。
     *
     * @param scriptPath 类路径脚本路径（支持 {@code lua/xxx.lua}、{@code /lua/xxx.lua} 或 {@code classpath:lua/xxx.lua}）
     * @return Redis 返回的 40 位十六进制 SHA1 摘要
     */
    public String getOrLoadSha(String scriptPath) {
        String normalizedPath = normalizeScriptPath(scriptPath);
        String cached = shaCache.get(normalizedPath);
        if (cached != null) {
            return cached;
        }
        return reloadScript(normalizedPath);
    }

    /**
     * 强制重新向 Redis 执行 {@code SCRIPT LOAD} 刷新指定脚本的 SHA1 缓存（常用于处理外部 Pipeline 的 NOSCRIPT 恢复）。
     */
    public String reloadScript(String scriptPath) {
        String normalizedPath = normalizeScriptPath(scriptPath);
        String scriptContent = loadScriptContent(normalizedPath);
        // 避免在 ConcurrentHashMap 桶锁内执行网络 I/O，兼容虚拟线程并发调度
        String sha = redissonClient.getScript(StringCodec.INSTANCE).scriptLoad(scriptContent);
        if (sha == null || sha.isBlank()) {
            throw new IllegalStateException("redis: 加载 Lua 脚本未返回有效 SHA1: " + normalizedPath);
        }
        shaCache.put(normalizedPath, sha);
        return sha;
    }

    /**
     * 读取并缓存指定外置 Lua 脚本的 UTF-8 文本内容。
     */
    public String getScriptContent(String scriptPath) {
        return loadScriptContent(normalizeScriptPath(scriptPath));
    }

    /**
     * 主动失效指定脚本的 SHA1 缓存。
     */
    public void invalidateSha(String scriptPath) {
        shaCache.remove(normalizeScriptPath(scriptPath));
    }

    /**
     * 清空本地 SHA1 缓存（保留源码缓存）。
     */
    public void clearShaCache() {
        shaCache.clear();
    }

    /**
     * 使用默认读写模式（{@link RScript.Mode#READ_WRITE}）同步执行外置 Lua 脚本。
     */
    public <R> R evalSha(
            String scriptPath,
            RScript.ReturnType returnType,
            List<?> keys,
            Object... args
    ) {
        return evalSha(scriptPath, RScript.Mode.READ_WRITE, returnType, keys, args);
    }

    /**
     * 同步执行外置 Lua 脚本（固定使用 {@link StringCodec#INSTANCE}）；遇 {@code NOSCRIPT} 自动重载并重试一次。
     */
    public <R> R evalSha(
            String scriptPath,
            RScript.Mode mode,
            RScript.ReturnType returnType,
            List<?> keys,
            Object... args
    ) {
        validateEvalArgs(mode, returnType);
        String normalizedPath = normalizeScriptPath(scriptPath);
        String sha = getOrLoadSha(normalizedPath);
        List<Object> keyList = toObjectList(keys);
        Object[] safeArgs = args != null ? args : EMPTY_ARGS;
        RScript script = redissonClient.getScript(StringCodec.INSTANCE);
        try {
            return script.evalSha(mode, sha, returnType, keyList, safeArgs);
        } catch (RuntimeException ex) {
            if (!isNoScriptException(ex)) {
                throw ex;
            }
            log.warn("Redis Lua 脚本缓存未命中(NOSCRIPT)，自动重载并重试一次: scriptPath={}", normalizedPath);
            String reloadedSha = reloadScript(normalizedPath);
            return script.evalSha(mode, reloadedSha, returnType, keyList, safeArgs);
        }
    }

    /**
     * 使用默认读写模式（{@link RScript.Mode#READ_WRITE}）异步执行外置 Lua 脚本。
     */
    public <R> CompletableFuture<R> evalShaAsync(
            String scriptPath,
            RScript.ReturnType returnType,
            List<?> keys,
            Object... args
    ) {
        return evalShaAsync(scriptPath, RScript.Mode.READ_WRITE, returnType, keys, args);
    }

    /**
     * 异步执行外置 Lua 脚本（固定使用 {@link StringCodec#INSTANCE}）；遇 {@code NOSCRIPT} 自动异步重载并重试一次。
     */
    public <R> CompletableFuture<R> evalShaAsync(
            String scriptPath,
            RScript.Mode mode,
            RScript.ReturnType returnType,
            List<?> keys,
            Object... args
    ) {
        validateEvalArgs(mode, returnType);
        String normalizedPath = normalizeScriptPath(scriptPath);
        List<Object> keyList = toObjectList(keys);
        Object[] safeArgs = args != null ? args : EMPTY_ARGS;
        RScript script = redissonClient.getScript(StringCodec.INSTANCE);

        String cachedSha = shaCache.get(normalizedPath);
        CompletionStage<String> shaStage = (cachedSha != null)
                ? CompletableFuture.completedFuture(cachedSha)
                : loadScriptAsync(normalizedPath, script);

        CompletionStage<R> firstAttempt = shaStage
                .thenCompose(sha -> invokeEvalShaAsync(script, mode, sha, returnType, keyList, safeArgs));
        CompletionStage<CompletionStage<R>> recovered = firstAttempt.handle((value, throwable) -> {
            if (throwable == null) {
                return CompletableFuture.completedFuture(value);
            }
            Throwable root = unwrapCompletionException(throwable);
            if (!isNoScriptException(root)) {
                return CompletableFuture.<R>failedFuture(root);
            }
            log.warn("Redis 异步 Lua 脚本缓存未命中(NOSCRIPT)，自动重载并重试一次: scriptPath={}", normalizedPath);
            return loadScriptAsync(normalizedPath, script)
                    .thenCompose(newSha -> invokeEvalShaAsync(script, mode, newSha, returnType, keyList, safeArgs));
        });
        return recovered.thenCompose(stage -> stage).toCompletableFuture();
    }

    /**
     * 在既有 {@link RBatch} Pipeline 中追加一次外置 Lua 脚本的 {@code evalShaAsync} 调用，
     * 固定使用 {@link StringCodec#INSTANCE} 并确保脚本 SHA1 已加载。
     */
    public <R> RFuture<R> evalShaInBatch(
            RBatch batch,
            String scriptPath,
            RScript.Mode mode,
            RScript.ReturnType returnType,
            List<?> keys,
            Object... args
    ) {
        if (batch == null) {
            throw new IllegalArgumentException("redis: batch 不能为空");
        }
        validateEvalArgs(mode, returnType);
        String sha = getOrLoadSha(scriptPath);
        List<Object> keyList = toObjectList(keys);
        Object[] safeArgs = args != null ? args : EMPTY_ARGS;
        return batch.getScript(StringCodec.INSTANCE).evalShaAsync(mode, sha, returnType, keyList, safeArgs);
    }

    /**
     * 判断异常链中是否包含 Redis {@code NOSCRIPT} 脚本缓存未命中错误。
     */
    public static boolean isNoScriptException(Throwable throwable) {
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable current = throwable;
        while (current != null && visited.add(current)) {
            if (current.getClass().getSimpleName().contains("NoScript")) {
                return true;
            }
            String message = current.getMessage();
            if (message != null && message.toUpperCase(Locale.ROOT).contains("NOSCRIPT")) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private CompletionStage<String> loadScriptAsync(String normalizedPath, RScript script) {
        String content = loadScriptContent(normalizedPath);
        RFuture<String> future = script.scriptLoadAsync(content);
        if (future == null) {
            return CompletableFuture.failedFuture(
                    new IllegalStateException("redis: 异步加载 Lua 脚本未返回有效 Future: " + normalizedPath));
        }
        return future.thenApply(sha -> {
            if (sha == null || sha.isBlank()) {
                throw new IllegalStateException("redis: 加载 Lua 脚本未返回有效 SHA1: " + normalizedPath);
            }
            shaCache.put(normalizedPath, sha);
            return sha;
        });
    }

    private <R> CompletionStage<R> invokeEvalShaAsync(
            RScript script,
            RScript.Mode mode,
            String sha,
            RScript.ReturnType returnType,
            List<Object> keyList,
            Object[] args
    ) {
        RFuture<R> future = script.evalShaAsync(mode, sha, returnType, keyList, args);
        if (future == null) {
            return CompletableFuture.failedFuture(new IllegalStateException("redis: evalShaAsync 返回空 Future"));
        }
        return future;
    }

    private String loadScriptContent(String normalizedPath) {
        String cached = scriptContentCache.get(normalizedPath);
        if (cached != null) {
            return cached;
        }
        Resource resource = resourceLoader.getResource(normalizedPath);
        if (!resource.exists()) {
            throw new IllegalStateException("redis: 未找到外置 Lua 脚本资源: " + normalizedPath);
        }
        try (InputStream in = resource.getInputStream()) {
            String content = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            if (content.isBlank()) {
                throw new IllegalStateException("redis: 外置 Lua 脚本内容为空: " + normalizedPath);
            }
            scriptContentCache.putIfAbsent(normalizedPath, content);
            return scriptContentCache.get(normalizedPath);
        } catch (IOException ex) {
            throw new IllegalStateException("redis: 读取外置 Lua 脚本失败: " + normalizedPath, ex);
        }
    }

    static String normalizeScriptPath(String scriptPath) {
        if (scriptPath == null || scriptPath.isBlank()) {
            throw new IllegalArgumentException("redis: scriptPath 不能为空");
        }
        String trimmed = scriptPath.trim();
        if (trimmed.startsWith(CLASSPATH_PREFIX)) {
            String rest = trimmed.substring(CLASSPATH_PREFIX.length());
            while (rest.startsWith("/")) {
                rest = rest.substring(1);
            }
            if (rest.isEmpty()) {
                throw new IllegalArgumentException("redis: scriptPath 不能为空路径: " + scriptPath);
            }
            return CLASSPATH_PREFIX + rest;
        }
        while (trimmed.startsWith("/")) {
            trimmed = trimmed.substring(1);
        }
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("redis: scriptPath 不能为空路径: " + scriptPath);
        }
        return CLASSPATH_PREFIX + trimmed;
    }

    private static void validateEvalArgs(RScript.Mode mode, RScript.ReturnType returnType) {
        if (mode == null) {
            throw new IllegalArgumentException("redis: RScript.Mode 不能为空");
        }
        if (returnType == null) {
            throw new IllegalArgumentException("redis: RScript.ReturnType 不能为空");
        }
    }

    private static List<Object> toObjectList(List<?> keys) {
        if (keys == null || keys.isEmpty()) {
            return Collections.emptyList();
        }
        return new ArrayList<>(keys);
    }

    private static Throwable unwrapCompletionException(Throwable throwable) {
        Throwable current = throwable;
        while ((current instanceof CompletionException || current instanceof ExecutionException)
                && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }
}
