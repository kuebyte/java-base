package io.github.kuebyte.base.storage;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 有界内存对象存储客户端（provider=noop），适用于无 MinIO/S3 依赖的本地开发与单元测试。
 * <p>
 * 内置最大条目数、单对象字节上限与总内存字节上限，采用访问序 LRU 自动淘汰旧条目，防止测试或本地开发场景下无界增长导致 OOM。
 */
public class NoopObjectStorageClient implements ObjectStorageClient {

    public static final int DEFAULT_MAX_ENTRIES = StorageProperties.DEFAULT_NOOP_MAX_ENTRIES;
    public static final long DEFAULT_MAX_OBJECT_BYTES = StorageProperties.DEFAULT_NOOP_MAX_OBJECT_BYTES;
    public static final long DEFAULT_MAX_TOTAL_BYTES = StorageProperties.DEFAULT_NOOP_MAX_TOTAL_BYTES;

    private static final String DEFAULT_PUBLIC_BASE_URL = "http://127.0.0.1:9000/storage";
    private static final int READ_BUFFER_SIZE = 8192;

    private final String publicBaseUrl;
    private final int maxEntries;
    private final long maxObjectBytes;
    private final long maxTotalBytes;
    private final ReentrantLock lock = new ReentrantLock();
    private final LinkedHashMap<String, byte[]> memoryStore = new LinkedHashMap<>(16, 0.75f, true);
    private long currentTotalBytes;

    public NoopObjectStorageClient(String publicBaseUrl) {
        this(publicBaseUrl, DEFAULT_MAX_ENTRIES, DEFAULT_MAX_OBJECT_BYTES, DEFAULT_MAX_TOTAL_BYTES);
    }

    public NoopObjectStorageClient(StorageProperties properties) {
        this(
                properties != null ? properties.getPublicBaseUrl() : null,
                resolveMaxEntries(properties),
                resolveMaxObjectBytes(properties),
                resolveMaxTotalBytes(properties)
        );
    }

    public NoopObjectStorageClient(String publicBaseUrl, int maxEntries, long maxObjectBytes, long maxTotalBytes) {
        if (maxEntries <= 0) {
            throw new IllegalArgumentException("maxEntries 必须大于 0: " + maxEntries);
        }
        if (maxObjectBytes <= 0L) {
            throw new IllegalArgumentException("maxObjectBytes 必须大于 0: " + maxObjectBytes);
        }
        if (maxTotalBytes < maxObjectBytes) {
            throw new IllegalArgumentException(
                    "maxTotalBytes (" + maxTotalBytes + ") 不能小于 maxObjectBytes (" + maxObjectBytes + ")");
        }
        this.publicBaseUrl = (publicBaseUrl != null && !publicBaseUrl.isBlank())
                ? publicBaseUrl.trim()
                : DEFAULT_PUBLIC_BASE_URL;
        this.maxEntries = maxEntries;
        this.maxObjectBytes = maxObjectBytes;
        this.maxTotalBytes = maxTotalBytes;
    }

    private static int resolveMaxEntries(StorageProperties properties) {
        if (properties == null || properties.getNoopMaxEntries() <= 0) {
            return DEFAULT_MAX_ENTRIES;
        }
        return properties.getNoopMaxEntries();
    }

    private static long resolveMaxObjectBytes(StorageProperties properties) {
        long objectCap = (properties != null && properties.getNoopMaxObjectBytes() > 0L)
                ? properties.getNoopMaxObjectBytes()
                : DEFAULT_MAX_OBJECT_BYTES;
        if (properties != null && properties.getMaxFileSize() > 0L) {
            objectCap = Math.min(objectCap, properties.getMaxFileSize());
        }
        return objectCap;
    }

    private static long resolveMaxTotalBytes(StorageProperties properties) {
        long objectCap = resolveMaxObjectBytes(properties);
        long totalCap = (properties != null && properties.getNoopMaxTotalBytes() > 0L)
                ? properties.getNoopMaxTotalBytes()
                : DEFAULT_MAX_TOTAL_BYTES;
        return Math.max(totalCap, objectCap);
    }

    @Override
    public PresignPutResult presignPutObject(String key, String contentType, long expireSeconds) {
        String normalizedKey = S3ObjectStorageClient.normalizeObjectKey(key);
        if (normalizedKey.isEmpty()) {
            throw new IllegalArgumentException("对象键不能为空");
        }
        long ttl = expireSeconds > 0L ? expireSeconds : 900L;
        String url = publicUrl(normalizedKey);
        Map<String, String> headers = (contentType != null && !contentType.isBlank())
                ? Map.of("Content-Type", contentType.trim())
                : Collections.emptyMap();
        return new PresignPutResult(
                url + "?noop-presign=1",
                "PUT",
                normalizedKey,
                url,
                headers,
                Instant.now().plusSeconds(ttl).getEpochSecond()
        );
    }

    @Override
    public String putObject(String key, InputStream inputStream, long contentLength, String contentType) {
        String normalizedKey = S3ObjectStorageClient.normalizeObjectKey(key);
        if (normalizedKey.isEmpty()) {
            throw new IllegalArgumentException("对象键不能为空");
        }
        if (contentLength >= 0L) {
            validateFileSize(contentLength);
        }

        // 在锁外执行受限流读取，避免慢流阻塞缓存访问并及时拦截超限大对象
        byte[] data = readBoundedBytes(inputStream, maxObjectBytes);
        storeBounded(normalizedKey, data);
        return publicUrl(normalizedKey);
    }

    @Override
    public void deleteObject(String key) {
        String normalizedKey = S3ObjectStorageClient.normalizeObjectKey(key);
        lock.lock();
        try {
            byte[] removed = memoryStore.remove(normalizedKey);
            if (removed != null) {
                currentTotalBytes -= removed.length;
            }
        } finally {
            lock.unlock();
        }
    }

    @Override
    public String publicUrl(String key) {
        return S3ObjectStorageClient.joinPublicUrl(publicBaseUrl, key);
    }

    @Override
    public void validateFileSize(long size) {
        if (size < 0L) {
            throw new IllegalArgumentException("文件大小不能为负数: " + size);
        }
        if (size > maxObjectBytes) {
            throw new IllegalArgumentException("文件大小 " + size + " 字节超过内存存储单对象上限 " + maxObjectBytes + " 字节");
        }
    }

    @Override
    public void validateContentType(String contentType) {
        // noop 模式不限制媒体类型
    }

    /**
     * 返回当前缓存在内存中的对象条目数。
     */
    public int storedEntryCount() {
        lock.lock();
        try {
            return memoryStore.size();
        } finally {
            lock.unlock();
        }
    }

    /**
     * 返回当前缓存在内存中的对象总字节数。
     */
    public long storedTotalBytes() {
        lock.lock();
        try {
            return currentTotalBytes;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 读取缓存对象字节副本（命中后刷新 LRU 活跃度），不存在返回 {@code null}。
     */
    public byte[] getStoredBytes(String key) {
        String normalizedKey = S3ObjectStorageClient.normalizeObjectKey(key);
        lock.lock();
        try {
            byte[] value = memoryStore.get(normalizedKey);
            return value != null ? Arrays.copyOf(value, value.length) : null;
        } finally {
            lock.unlock();
        }
    }

    public int getMaxEntries() {
        return maxEntries;
    }

    public long getMaxObjectBytes() {
        return maxObjectBytes;
    }

    public long getMaxTotalBytes() {
        return maxTotalBytes;
    }

    private void storeBounded(String normalizedKey, byte[] data) {
        lock.lock();
        try {
            byte[] previous = memoryStore.remove(normalizedKey);
            if (previous != null) {
                currentTotalBytes -= previous.length;
            }

            // 先按总容量与条目数逐出最久未访问条目，确保写入后严格不超界
            while (!memoryStore.isEmpty()
                    && (memoryStore.size() >= maxEntries || currentTotalBytes + data.length > maxTotalBytes)) {
                Iterator<Map.Entry<String, byte[]>> iterator = memoryStore.entrySet().iterator();
                Map.Entry<String, byte[]> eldest = iterator.next();
                iterator.remove();
                currentTotalBytes -= eldest.getValue().length;
            }

            memoryStore.put(normalizedKey, data);
            currentTotalBytes += data.length;
        } finally {
            lock.unlock();
        }
    }

    private static byte[] readBoundedBytes(InputStream inputStream, long maxBytes) {
        if (inputStream == null) {
            return new byte[0];
        }
        int initialCapacity = (int) Math.min(READ_BUFFER_SIZE, maxBytes);
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(initialCapacity, 0));
        byte[] buffer = new byte[READ_BUFFER_SIZE];
        long total = 0L;
        try {
            int n;
            while ((n = inputStream.read(buffer)) != -1) {
                if (n == 0) {
                    continue;
                }
                total += n;
                if (total > maxBytes) {
                    throw new IllegalArgumentException("上传对象大小超过内存存储单对象上限 " + maxBytes + " 字节");
                }
                out.write(buffer, 0, n);
            }
            return out.toByteArray();
        } catch (IOException ex) {
            throw new IllegalStateException("读取上传流失败", ex);
        }
    }
}
