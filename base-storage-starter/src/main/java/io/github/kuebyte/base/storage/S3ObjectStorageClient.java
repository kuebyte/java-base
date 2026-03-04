package io.github.kuebyte.base.storage;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.apache5.Apache5HttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.PresignedPutObjectRequest;
import software.amazon.awssdk.services.s3.presigner.model.PutObjectPresignRequest;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 基于 AWS SDK for Java v2 的双 Endpoint S3/MinIO 客户端实现：
 * <ul>
 *     <li>{@code internalClient} 绑定 {@code internalEndpoint}，负责服务端内网上传与删除，并配置 HTTP 连接与请求超时；</li>
 *     <li>{@code presigner} 绑定 {@code publicEndpoint}，负责无网络探测离线生成浏览器直传 SigV4 预签名 URL；</li>
 *     <li>支持由 Spring 容器独立托管 {@link S3Client} 与 {@link S3Presigner} 生命周期，也支持独立实例化后通过 {@link #close()} 释放。</li>
 * </ul>
 */
public class S3ObjectStorageClient implements ObjectStorageClient, AutoCloseable {

    private static final String DEFAULT_REGION = "us-east-1";
    private static final long MIN_PRESIGN_SECONDS = 1L;
    private static final long MAX_PRESIGN_SECONDS = 7L * 24L * 3600L;
    private static final long DEFAULT_PRESIGN_SECONDS = 900L;
    private static final long DEFAULT_UNKNOWN_LENGTH_MAX_BYTES = 100L * 1024L * 1024L;
    private static final int DEFAULT_IN_MEMORY_SPILL_THRESHOLD_BYTES = 4 * 1024 * 1024;
    private static final int STREAM_BUFFER_SIZE = 8192;

    private final S3Client internalClient;
    private final S3Presigner presigner;
    private final boolean ownsClients;
    private final String bucket;
    private final String publicBaseUrl;
    private final long defaultPresignTtlSeconds;
    private final long maxFileSize;
    private final Set<String> allowedContentTypes;
    private final int inMemorySpillThresholdBytes;

    public S3ObjectStorageClient(StorageProperties properties) {
        this(properties, createOwnedClientPair(properties), true, DEFAULT_IN_MEMORY_SPILL_THRESHOLD_BYTES);
    }

    public S3ObjectStorageClient(StorageProperties properties, S3Client internalClient, S3Presigner presigner) {
        this(properties, new ClientPair(internalClient, presigner), false, DEFAULT_IN_MEMORY_SPILL_THRESHOLD_BYTES);
    }

    S3ObjectStorageClient(
            StorageProperties properties,
            S3Client internalClient,
            S3Presigner presigner,
            int inMemorySpillThresholdBytes
    ) {
        this(properties, new ClientPair(internalClient, presigner), false, inMemorySpillThresholdBytes);
    }

    private S3ObjectStorageClient(
            StorageProperties properties,
            ClientPair clients,
            boolean ownsClients,
            int inMemorySpillThresholdBytes
    ) {
        if (properties == null) {
            throw new IllegalArgumentException("对象存储配置不能为空");
        }
        if (clients.internalClient() == null) {
            throw new IllegalArgumentException("S3Client 不能为空");
        }
        if (clients.presigner() == null) {
            throw new IllegalArgumentException("S3Presigner 不能为空");
        }
        try {
            this.bucket = requireNonBlank(properties.getBucket(), "bucket 不能为空");
            if (properties.getMaxFileSize() < 0L) {
                throw new IllegalArgumentException("maxFileSize 不能为负数");
            }

            long ttl = properties.getPresignTtlSeconds() > 0L ? properties.getPresignTtlSeconds() : DEFAULT_PRESIGN_SECONDS;
            if (ttl < MIN_PRESIGN_SECONDS || ttl > MAX_PRESIGN_SECONDS) {
                throw new IllegalArgumentException("presignTtlSeconds 超出允许范围 (1s~7d): " + ttl);
            }
            this.defaultPresignTtlSeconds = ttl;
            this.maxFileSize = properties.getMaxFileSize();
            this.allowedContentTypes = normalizeAllowedContentTypes(properties.getAllowedContentTypes());
            this.inMemorySpillThresholdBytes = inMemorySpillThresholdBytes > 0
                    ? inMemorySpillThresholdBytes : DEFAULT_IN_MEMORY_SPILL_THRESHOLD_BYTES;

            String configuredBase = properties.getPublicBaseUrl() != null ? properties.getPublicBaseUrl().trim() : "";
            if (!configuredBase.isEmpty()) {
                this.publicBaseUrl = stripTrailingSlashes(configuredBase);
            } else {
                URI publicUri = parseEndpointUri(properties.resolvePublicEndpoint(), "publicEndpoint");
                this.publicBaseUrl = derivePublicBaseUrl(publicUri, this.bucket, properties.isPathStyleAccess());
            }

            this.internalClient = clients.internalClient();
            this.presigner = clients.presigner();
            this.ownsClients = ownsClients;
        } catch (RuntimeException ex) {
            if (ownsClients) {
                closeQuietly(clients.presigner(), clients.internalClient());
            }
            throw ex;
        }
    }

    /**
     * 按配置创建绑定内网端点与超时参数的标准 {@link S3Client}，适合注册为独立 Spring Bean。
     */
    public static S3Client createS3Client(StorageProperties properties) {
        if (properties == null) {
            throw new IllegalArgumentException("对象存储配置不能为空");
        }
        String accessKey = requireNonBlank(properties.getAccessKey(), "accessKey 不能为空");
        String secretKey = requireNonBlank(properties.getSecretKey(), "secretKey 不能为空");
        URI internalUri = parseEndpointUri(properties.resolveInternalEndpoint(), "internalEndpoint");
        Region region = resolveRegion(properties);

        Duration connectTimeout = properties.resolveConnectTimeout();
        Duration socketTimeout = properties.resolveSocketTimeout();
        Duration apiCallTimeout = properties.resolveApiCallTimeout();
        Duration apiCallAttemptTimeout = properties.resolveApiCallAttemptTimeout();

        StaticCredentialsProvider credentialsProvider = StaticCredentialsProvider.create(
                AwsBasicCredentials.create(accessKey, secretKey));
        S3Configuration s3Config = S3Configuration.builder()
                .pathStyleAccessEnabled(properties.isPathStyleAccess())
                .build();

        // 通过 httpClientBuilder 交由 S3Client 托管底层 HTTP 连接池，S3Client.close() 时一并释放
        Apache5HttpClient.Builder httpClientBuilder = Apache5HttpClient.builder()
                .connectionTimeout(connectTimeout)
                .connectionAcquisitionTimeout(connectTimeout)
                .socketTimeout(socketTimeout);

        ClientOverrideConfiguration overrideConfig = ClientOverrideConfiguration.builder()
                .apiCallTimeout(apiCallTimeout)
                .apiCallAttemptTimeout(apiCallAttemptTimeout)
                .build();

        return S3Client.builder()
                .endpointOverride(internalUri)
                .region(region)
                .credentialsProvider(credentialsProvider)
                .serviceConfiguration(s3Config)
                .httpClientBuilder(httpClientBuilder)
                .overrideConfiguration(overrideConfig)
                .build();
    }

    /**
     * 按配置创建绑定公网预签名端点的离线 SigV4 {@link S3Presigner}，适合注册为独立 Spring Bean。
     */
    public static S3Presigner createS3Presigner(StorageProperties properties) {
        if (properties == null) {
            throw new IllegalArgumentException("对象存储配置不能为空");
        }
        String accessKey = requireNonBlank(properties.getAccessKey(), "accessKey 不能为空");
        String secretKey = requireNonBlank(properties.getSecretKey(), "secretKey 不能为空");
        URI publicUri = parseEndpointUri(properties.resolvePublicEndpoint(), "publicEndpoint");
        Region region = resolveRegion(properties);

        StaticCredentialsProvider credentialsProvider = StaticCredentialsProvider.create(
                AwsBasicCredentials.create(accessKey, secretKey));
        S3Configuration s3Config = S3Configuration.builder()
                .pathStyleAccessEnabled(properties.isPathStyleAccess())
                .build();

        return S3Presigner.builder()
                .endpointOverride(publicUri)
                .region(region)
                .credentialsProvider(credentialsProvider)
                .serviceConfiguration(s3Config)
                .build();
    }

    private static ClientPair createOwnedClientPair(StorageProperties properties) {
        if (properties == null) {
            throw new IllegalArgumentException("对象存储配置不能为空");
        }
        // 在创建底层连接池前先校验关键配置，避免无效配置短暂打开连接资源
        requireNonBlank(properties.getBucket(), "bucket 不能为空");
        if (properties.getMaxFileSize() < 0L) {
            throw new IllegalArgumentException("maxFileSize 不能为负数");
        }
        long ttl = properties.getPresignTtlSeconds() > 0L ? properties.getPresignTtlSeconds() : DEFAULT_PRESIGN_SECONDS;
        if (ttl < MIN_PRESIGN_SECONDS || ttl > MAX_PRESIGN_SECONDS) {
            throw new IllegalArgumentException("presignTtlSeconds 超出允许范围 (1s~7d): " + ttl);
        }

        S3Client client = createS3Client(properties);
        try {
            S3Presigner createdPresigner = createS3Presigner(properties);
            return new ClientPair(client, createdPresigner);
        } catch (RuntimeException ex) {
            closeQuietly(null, client);
            throw ex;
        }
    }

    private static Region resolveRegion(StorageProperties properties) {
        String regionName = (properties.getRegion() == null || properties.getRegion().isBlank())
                ? DEFAULT_REGION : properties.getRegion().trim();
        return Region.of(regionName);
    }

    @Override
    public PresignPutResult presignPutObject(String key, String contentType, long expireSeconds) {
        String normalizedKey = normalizeObjectKey(key);
        if (normalizedKey.isEmpty()) {
            throw new IllegalArgumentException("对象键不能为空");
        }
        long ttl = expireSeconds > 0L ? expireSeconds : defaultPresignTtlSeconds;
        if (ttl < MIN_PRESIGN_SECONDS || ttl > MAX_PRESIGN_SECONDS) {
            throw new IllegalArgumentException("预签名有效期超出 SigV4 允许范围 (1s~7d): " + ttl);
        }

        String ct = contentType != null ? contentType.trim() : "";
        if (!ct.isEmpty()) {
            validateContentType(ct);
        }

        PutObjectRequest.Builder putBuilder = PutObjectRequest.builder()
                .bucket(bucket)
                .key(normalizedKey);
        Map<String, String> headers = Collections.emptyMap();
        if (!ct.isEmpty()) {
            putBuilder.contentType(ct);
            headers = Map.of("Content-Type", ct);
        }

        PutObjectPresignRequest presignRequest = PutObjectPresignRequest.builder()
                .signatureDuration(Duration.ofSeconds(ttl))
                .putObjectRequest(putBuilder.build())
                .build();

        PresignedPutObjectRequest presigned = presigner.presignPutObject(presignRequest);
        long expireAt = Instant.now().plusSeconds(ttl).getEpochSecond();

        return new PresignPutResult(
                presigned.url().toString(),
                "PUT",
                normalizedKey,
                publicUrl(normalizedKey),
                headers,
                expireAt
        );
    }

    @Override
    public String putObject(String key, InputStream inputStream, long contentLength, String contentType) {
        String normalizedKey = normalizeObjectKey(key);
        if (normalizedKey.isEmpty()) {
            throw new IllegalArgumentException("对象键不能为空");
        }
        if (inputStream == null) {
            throw new IllegalArgumentException("上传数据流不能为空");
        }
        String ct = contentType != null ? contentType.trim() : "";
        if (!ct.isEmpty()) {
            validateContentType(ct);
        }

        PutObjectRequest.Builder reqBuilder = PutObjectRequest.builder()
                .bucket(bucket)
                .key(normalizedKey);
        if (!ct.isEmpty()) {
            reqBuilder.contentType(ct);
        }

        if (contentLength >= 0L) {
            validateFileSize(contentLength);
            reqBuilder.contentLength(contentLength);
            internalClient.putObject(reqBuilder.build(), RequestBody.fromInputStream(inputStream, contentLength));
            return publicUrl(normalizedKey);
        }

        // 未知长度流（contentLength < 0）在读取阶段执行上限校验并确定精确字节数，超出内存阈值时自动落盘临时文件防 OOM
        long maxAllowedBytes = maxFileSize > 0L ? maxFileSize : DEFAULT_UNKNOWN_LENGTH_MAX_BYTES;
        try (BufferedPayload payload = readUnknownLengthPayload(inputStream, maxAllowedBytes, inMemorySpillThresholdBytes)) {
            reqBuilder.contentLength(payload.length());
            internalClient.putObject(reqBuilder.build(), payload.toRequestBody());
            return publicUrl(normalizedKey);
        }
    }

    @Override
    public void deleteObject(String key) {
        String normalizedKey = normalizeObjectKey(key);
        if (normalizedKey.isEmpty()) {
            throw new IllegalArgumentException("对象键不能为空");
        }
        internalClient.deleteObject(DeleteObjectRequest.builder()
                .bucket(bucket)
                .key(normalizedKey)
                .build());
    }

    @Override
    public String publicUrl(String key) {
        return joinPublicUrl(publicBaseUrl, key);
    }

    @Override
    public void validateFileSize(long size) {
        if (size < 0L) {
            throw new IllegalArgumentException("文件大小不能为负数: " + size);
        }
        if (maxFileSize > 0L && size > maxFileSize) {
            throw new IllegalArgumentException("文件大小 " + size + " 字节超过上限 " + maxFileSize + " 字节");
        }
    }

    @Override
    public void validateContentType(String contentType) {
        if (allowedContentTypes.isEmpty()) {
            return;
        }
        String normalized = normalizeMediaType(contentType);
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException("媒体类型不能为空");
        }
        if (allowedContentTypes.contains(normalized)) {
            return;
        }
        int slash = normalized.indexOf('/');
        if (slash > 0) {
            String wildcard = normalized.substring(0, slash) + "/*";
            if (allowedContentTypes.contains(wildcard)) {
                return;
            }
        }
        throw new IllegalArgumentException("不支持的媒体类型 " + contentType + "，允许列表: " + allowedContentTypes);
    }

    @Override
    public void close() {
        if (!ownsClients) {
            return;
        }
        RuntimeException failure = null;
        try {
            presigner.close();
        } catch (RuntimeException ex) {
            failure = ex;
        }
        try {
            internalClient.close();
        } catch (RuntimeException ex) {
            if (failure != null) {
                failure.addSuppressed(ex);
            } else {
                failure = ex;
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    private static void closeQuietly(S3Presigner presigner, S3Client client) {
        if (presigner != null) {
            try {
                presigner.close();
            } catch (RuntimeException ignored) {
                // 初始化异常兜底释放
            }
        }
        if (client != null) {
            try {
                client.close();
            } catch (RuntimeException ignored) {
                // 初始化异常兜底释放
            }
        }
    }

    private static BufferedPayload readUnknownLengthPayload(
            InputStream inputStream,
            long maxAllowedBytes,
            int spillThresholdBytes
    ) {
        ByteArrayOutputStream memory = new ByteArrayOutputStream(Math.min(STREAM_BUFFER_SIZE, spillThresholdBytes));
        Path tempFile = null;
        OutputStream fileOut = null;
        long totalRead = 0L;
        byte[] buffer = new byte[STREAM_BUFFER_SIZE];

        try {
            int n;
            while ((n = inputStream.read(buffer)) != -1) {
                if (n == 0) {
                    continue;
                }
                totalRead += n;
                if (totalRead > maxAllowedBytes) {
                    throw new IllegalArgumentException("文件大小超过上限 " + maxAllowedBytes + " 字节");
                }
                if (fileOut == null && totalRead > spillThresholdBytes) {
                    tempFile = Files.createTempFile("base-storage-upload-", ".tmp");
                    fileOut = Files.newOutputStream(tempFile);
                    memory.writeTo(fileOut);
                    memory = null;
                }
                if (fileOut != null) {
                    fileOut.write(buffer, 0, n);
                } else {
                    memory.write(buffer, 0, n);
                }
            }
            if (fileOut != null) {
                fileOut.close();
                fileOut = null;
                return new BufferedPayload(null, tempFile, totalRead);
            }
            return new BufferedPayload(memory.toByteArray(), null, totalRead);
        } catch (RuntimeException ex) {
            cleanupTempStream(fileOut, tempFile);
            throw ex;
        } catch (IOException ex) {
            cleanupTempStream(fileOut, tempFile);
            throw new IllegalStateException("读取未知长度上传数据流失败", ex);
        }
    }

    private static void cleanupTempStream(OutputStream fileOut, Path tempFile) {
        if (fileOut != null) {
            try {
                fileOut.close();
            } catch (IOException ignored) {
                // 忽略异常回滚阶段关闭失败
            }
        }
        if (tempFile != null) {
            try {
                Files.deleteIfExists(tempFile);
            } catch (IOException ignored) {
                // 忽略临时文件删除失败
            }
        }
    }

    private record ClientPair(S3Client internalClient, S3Presigner presigner) {
    }

    private record BufferedPayload(byte[] bytes, Path tempFile, long length) implements AutoCloseable {
        RequestBody toRequestBody() {
            if (tempFile != null) {
                return RequestBody.fromFile(tempFile);
            }
            return RequestBody.fromBytes(bytes != null ? bytes : new byte[0]);
        }

        @Override
        public void close() {
            if (tempFile != null) {
                try {
                    Files.deleteIfExists(tempFile);
                } catch (IOException ignored) {
                    // 忽略临时文件清理失败
                }
            }
        }
    }

    static String normalizeObjectKey(String key) {
        if (key == null) {
            return "";
        }
        String trimmed = key.trim();
        int idx = 0;
        while (idx < trimmed.length() && trimmed.charAt(idx) == '/') {
            idx++;
        }
        return trimmed.substring(idx);
    }

    static String joinPublicUrl(String baseUrl, String objectKey) {
        String base = stripTrailingSlashes(baseUrl != null ? baseUrl.trim() : "");
        String key = normalizeObjectKey(objectKey);
        if (base.isEmpty()) {
            return key;
        }
        if (key.isEmpty()) {
            return base;
        }
        return base + "/" + key;
    }

    private static URI parseEndpointUri(String raw, String fieldName) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(fieldName + " 不能为空");
        }
        String candidate = raw.trim();
        if (!candidate.contains("://")) {
            candidate = "http://" + candidate;
        }
        URI uri = URI.create(candidate);
        String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase(Locale.ROOT) : "";
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new IllegalArgumentException(fieldName + " 仅支持 http 或 https 协议: " + raw);
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException(fieldName + " 缺少主机名: " + raw);
        }
        return uri;
    }

    private static String derivePublicBaseUrl(URI publicUri, String bucket, boolean pathStyleAccess) {
        String scheme = publicUri.getScheme();
        String authority = publicUri.getAuthority();
        if (pathStyleAccess) {
            return scheme + "://" + authority + "/" + bucket;
        }
        return scheme + "://" + bucket + "." + authority;
    }

    private static Set<String> normalizeAllowedContentTypes(List<String> types) {
        if (types == null || types.isEmpty()) {
            return Collections.emptySet();
        }
        Set<String> set = new LinkedHashSet<>();
        for (String item : types) {
            String normalized = normalizeMediaType(item);
            if (!normalized.isEmpty()) {
                set.add(normalized);
            }
        }
        return Collections.unmodifiableSet(set);
    }

    private static String normalizeMediaType(String contentType) {
        if (contentType == null) {
            return "";
        }
        int semicolon = contentType.indexOf(';');
        String mediaType = semicolon >= 0 ? contentType.substring(0, semicolon) : contentType;
        return mediaType.trim().toLowerCase(Locale.ROOT);
    }

    private static String stripTrailingSlashes(String value) {
        int end = value.length();
        while (end > 0 && value.charAt(end - 1) == '/') {
            end--;
        }
        return value.substring(0, end);
    }

    private static String requireNonBlank(String value, String message) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(message);
        }
        return value.trim();
    }
}
