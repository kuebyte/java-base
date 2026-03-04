package io.github.kuebyte.base.storage;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * 对象存储配置属性（绑定前缀：{@code base.storage}），兼容 MinIO/S3 双 Endpoint 模式。
 */
@Data
@ConfigurationProperties(prefix = "base.storage")
public class StorageProperties {

    public static final long DEFAULT_TIMEOUT_MS = 15_000L;
    public static final long DEFAULT_CONNECT_TIMEOUT_MS = 5_000L;
    public static final int DEFAULT_NOOP_MAX_ENTRIES = 256;
    public static final long DEFAULT_NOOP_MAX_OBJECT_BYTES = 4L * 1024L * 1024L;
    public static final long DEFAULT_NOOP_MAX_TOTAL_BYTES = 32L * 1024L * 1024L;

    /**
     * 是否启用对象存储客户端自动装配（默认 false；在公共配置或服务配置中开启）
     */
    private boolean enabled = false;

    /**
     * 存储提供方：s3 | minio | noop（默认 s3）
     */
    private String provider = "s3";

    /**
     * 服务端内网读写端点（如 http://127.0.0.1:9000 或 http://minio:9000）
     */
    private String internalEndpoint;

    /**
     * 兼容单端配置别名（当 internalEndpoint 未单独配置时自动回退）
     */
    private String endpoint;

    /**
     * 浏览器直传预签名端点（为空时回退至内网端点，避免 SigV4 Host 签名不匹配）
     */
    private String publicEndpoint;

    /**
     * 上传完成后的公开访问根地址（如 http://127.0.0.1:9000/media-bucket）
     */
    private String publicBaseUrl;

    /**
     * 存储桶名称（如 media-bucket）
     */
    private String bucket;

    /**
     * S3 区域标识（MinIO 默认 us-east-1）
     */
    private String region = "us-east-1";

    /**
     * 访问密钥 Access Key
     */
    private String accessKey;

    /**
     * 访问密钥 Secret Key
     */
    private String secretKey;

    /**
     * 是否强制使用 Path-Style 访问（MinIO 必须为 true）
     */
    private boolean pathStyleAccess = true;

    /**
     * 默认预签名有效期（秒，默认 900s = 15 分钟）
     */
    private long presignTtlSeconds = 900L;

    /**
     * 单文件允许最大字节数（默认 100 MiB，0 表示不限制）
     */
    private long maxFileSize = 104_857_600L;

    /**
     * 允许的 MIME 类型白名单（为空表示放行全部类型）
     */
    private List<String> allowedContentTypes = new ArrayList<>();

    /**
     * S3 单次完整 API 调用总超时时间（毫秒，默认 15000ms，对应 base.storage.timeout-ms）
     */
    private long timeoutMs = DEFAULT_TIMEOUT_MS;

    /**
     * HTTP 连接建立与连接池获取超时时间（毫秒，默认 5000ms）
     */
    private long connectTimeoutMs = DEFAULT_CONNECT_TIMEOUT_MS;

    /**
     * S3 单次重试尝试超时时间（毫秒，<=0 时自动回退为 timeoutMs）
     */
    private long apiCallAttemptTimeoutMs = 0L;

    /**
     * HTTP Socket 读写超时时间（毫秒，<=0 时自动回退为 apiCallAttemptTimeoutMs）
     */
    private long socketTimeoutMs = 0L;

    /**
     * Noop 内存存储最大缓存条目数（LRU 淘汰，默认 256）
     */
    private int noopMaxEntries = DEFAULT_NOOP_MAX_ENTRIES;

    /**
     * Noop 内存存储单个对象允许最大字节数（默认 4 MiB）
     */
    private long noopMaxObjectBytes = DEFAULT_NOOP_MAX_OBJECT_BYTES;

    /**
     * Noop 内存存储总字节容量上限（默认 32 MiB）
     */
    private long noopMaxTotalBytes = DEFAULT_NOOP_MAX_TOTAL_BYTES;

    /**
     * 解析实际生效的内网端点（优先 internalEndpoint，其次 endpoint）。
     */
    public String resolveInternalEndpoint() {
        if (internalEndpoint != null && !internalEndpoint.isBlank()) {
            return internalEndpoint.trim();
        }
        return endpoint != null ? endpoint.trim() : "";
    }

    /**
     * 解析实际生效的预签名公网端点（优先 publicEndpoint，为空则回退至内网端点）。
     */
    public String resolvePublicEndpoint() {
        if (publicEndpoint != null && !publicEndpoint.isBlank()) {
            return publicEndpoint.trim();
        }
        return resolveInternalEndpoint();
    }

    /**
     * 解析实际生效的 S3 完整 API 调用超时。
     */
    public Duration resolveApiCallTimeout() {
        if (timeoutMs < 0L) {
            throw new IllegalArgumentException("timeoutMs 不能为负数: " + timeoutMs);
        }
        long effective = timeoutMs > 0L ? timeoutMs : DEFAULT_TIMEOUT_MS;
        return Duration.ofMillis(effective);
    }

    /**
     * 解析实际生效的 S3 单次请求尝试超时（不超过总 API 调用超时）。
     */
    public Duration resolveApiCallAttemptTimeout() {
        if (apiCallAttemptTimeoutMs < 0L) {
            throw new IllegalArgumentException("apiCallAttemptTimeoutMs 不能为负数: " + apiCallAttemptTimeoutMs);
        }
        long apiTotalMs = resolveApiCallTimeout().toMillis();
        long effective = apiCallAttemptTimeoutMs > 0L
                ? Math.min(apiCallAttemptTimeoutMs, apiTotalMs)
                : apiTotalMs;
        return Duration.ofMillis(effective);
    }

    /**
     * 解析实际生效的 HTTP 连接建立与连接获取超时。
     */
    public Duration resolveConnectTimeout() {
        if (connectTimeoutMs < 0L) {
            throw new IllegalArgumentException("connectTimeoutMs 不能为负数: " + connectTimeoutMs);
        }
        long apiTotalMs = resolveApiCallTimeout().toMillis();
        long base = connectTimeoutMs > 0L ? connectTimeoutMs : DEFAULT_CONNECT_TIMEOUT_MS;
        return Duration.ofMillis(Math.min(base, apiTotalMs));
    }

    /**
     * 解析实际生效的 HTTP Socket 读写超时。
     */
    public Duration resolveSocketTimeout() {
        if (socketTimeoutMs < 0L) {
            throw new IllegalArgumentException("socketTimeoutMs 不能为负数: " + socketTimeoutMs);
        }
        long effective = socketTimeoutMs > 0L
                ? socketTimeoutMs
                : resolveApiCallAttemptTimeout().toMillis();
        return Duration.ofMillis(effective);
    }
}
