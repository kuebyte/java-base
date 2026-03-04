package io.github.kuebyte.base.storage;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.kuebyte.base.storage.autoconfigure.StorageAutoConfiguration;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 对象存储双 Endpoint 离线 SigV4 预签名、未知长度流上传、超时与独立 Bean 生命周期及有界 Noop 存储单元测试。
 */
class ObjectStorageClientTest {

    @Test
    void shouldGenerateOfflineSigV4PresignedUrlUsingPublicEndpoint() {
        StorageProperties props = new StorageProperties();
        props.setInternalEndpoint("http://minio-internal:9000");
        props.setPublicEndpoint("https://media.example.local:9443");
        props.setPublicBaseUrl("https://cdn.example.local/media-bucket/");
        props.setBucket("media-bucket");
        props.setRegion("us-east-1");
        props.setAccessKey("minioadmin");
        props.setSecretKey("dev-only-change-me");
        props.setPathStyleAccess(true);
        props.setPresignTtlSeconds(600L);
        props.setMaxFileSize(10 * 1024 * 1024L);
        props.setAllowedContentTypes(List.of("image/*", "video/mp4"));

        try (S3ObjectStorageClient client = new S3ObjectStorageClient(props)) {
            PresignPutResult result = client.presignPutObject("/media/2026/12/cover.png", "image/png", 300L);

            assertThat(result.method()).isEqualTo("PUT");
            assertThat(result.objectKey()).isEqualTo("media/2026/12/cover.png");
            assertThat(result.publicUrl()).isEqualTo("https://cdn.example.local/media-bucket/media/2026/12/cover.png");
            assertThat(result.headers()).containsEntry("Content-Type", "image/png");
            assertThat(result.expireAt()).isGreaterThan(0L);

            // 验证预签名 URL 严格使用公网 publicEndpoint、Path-Style 路径与合法 AWS SigV4 查询参数
            URI signedUri = URI.create(result.uploadUrl());
            assertThat(signedUri.getScheme()).isEqualTo("https");
            assertThat(signedUri.getHost()).isEqualTo("media.example.local");
            assertThat(signedUri.getPort()).isEqualTo(9443);
            assertThat(signedUri.getPath()).isEqualTo("/media-bucket/media/2026/12/cover.png");
            assertThat(signedUri.getQuery())
                    .contains("X-Amz-Algorithm=AWS4-HMAC-SHA256")
                    .contains("X-Amz-Credential=minioadmin")
                    .contains("X-Amz-Expires=300")
                    .contains("X-Amz-Signature=");

            // 验证大小与 MIME 白名单校验（含通配符与分号参数剥离）
            client.validateUpload(1024L, "image/webp; charset=utf-8");
            client.validateUpload(2048L, "VIDEO/MP4");
            assertThatThrownBy(() -> client.validateFileSize(20 * 1024 * 1024L))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> client.validateContentType("application/x-executable"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> client.presignPutObject("media/bad.exe", "application/octet-stream", 60L))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void shouldFallbackPublicEndpointAndDerivePublicBaseUrl() {
        StorageProperties props = new StorageProperties();
        props.setEndpoint("127.0.0.1:9000");
        props.setBucket("media-bucket");
        props.setAccessKey("minioadmin");
        props.setSecretKey("dev-only-change-me");
        props.setPathStyleAccess(true);

        try (S3ObjectStorageClient client = new S3ObjectStorageClient(props)) {
            assertThat(client.publicUrl("/a/b.jpg")).isEqualTo("http://127.0.0.1:9000/media-bucket/a/b.jpg");
            PresignPutResult res = client.presignPutObject("a/b.jpg", null, 0L);
            assertThat(res.uploadUrl()).startsWith("http://127.0.0.1:9000/media-bucket/a/b.jpg?");
            assertThat(res.headers()).isEmpty();
        }
    }

    @Test
    void putObjectShouldHandleNegativeContentLengthSafelyAndSpillLargeStreams() throws Exception {
        StorageProperties props = createValidProperties();
        props.setMaxFileSize(1024L);

        S3Client mockS3 = mock(S3Client.class);
        S3Presigner mockPresigner = mock(S3Presigner.class);
        when(mockS3.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
                .thenReturn(PutObjectResponse.builder().build());

        // 设置较小内存阈值（64B）验证内存直传与临时文件落盘双路径
        S3ObjectStorageClient client = new S3ObjectStorageClient(props, mockS3, mockPresigner, 64);

        // 1. 未知长度小流（<= 64B）：精确确定字节长度，不抛 IllegalArgumentException
        byte[] smallBytes = "hello-unknown-length".getBytes(StandardCharsets.UTF_8);
        String url1 = client.putObject("/docs/a.txt", new ByteArrayInputStream(smallBytes), -1L, "text/plain");
        assertThat(url1).isEqualTo("http://127.0.0.1:9000/media-bucket/docs/a.txt");

        ArgumentCaptor<PutObjectRequest> reqCaptor = ArgumentCaptor.forClass(PutObjectRequest.class);
        ArgumentCaptor<RequestBody> bodyCaptor = ArgumentCaptor.forClass(RequestBody.class);
        verify(mockS3).putObject(reqCaptor.capture(), bodyCaptor.capture());

        assertThat(reqCaptor.getValue().bucket()).isEqualTo("media-bucket");
        assertThat(reqCaptor.getValue().key()).isEqualTo("docs/a.txt");
        assertThat(reqCaptor.getValue().contentLength()).isEqualTo((long) smallBytes.length);
        assertThat(bodyCaptor.getValue().optionalContentLength()).contains((long) smallBytes.length);
        try (InputStream uploaded = bodyCaptor.getValue().contentStreamProvider().newStream()) {
            assertThat(uploaded.readAllBytes()).isEqualTo(smallBytes);
        }

        // 2. 未知长度大流（> 64B 且 <= 1024B）：自动落盘临时文件并在调用结束后清理
        byte[] mediumBytes = new byte[256];
        Arrays.fill(mediumBytes, (byte) 'X');
        when(mockS3.putObject(any(PutObjectRequest.class), any(RequestBody.class))).thenAnswer(invocation -> {
            PutObjectRequest req = invocation.getArgument(0);
            RequestBody body = invocation.getArgument(1);
            assertThat(req.contentLength()).isEqualTo(256L);
            assertThat(body.optionalContentLength()).contains(256L);
            try (InputStream in = body.contentStreamProvider().newStream()) {
                assertThat(in.readAllBytes()).isEqualTo(mediumBytes);
            }
            return PutObjectResponse.builder().build();
        });
        client.putObject("docs/medium.bin", new ByteArrayInputStream(mediumBytes), -1L, "application/octet-stream");

        // 3. 未知长度空流（0B）
        when(mockS3.putObject(any(PutObjectRequest.class), any(RequestBody.class))).thenAnswer(invocation -> {
            PutObjectRequest req = invocation.getArgument(0);
            RequestBody body = invocation.getArgument(1);
            assertThat(req.contentLength()).isZero();
            assertThat(body.optionalContentLength()).contains(0L);
            return PutObjectResponse.builder().build();
        });
        client.putObject("docs/empty.bin", new ByteArrayInputStream(new byte[0]), -1L, null);

        // 4. 未知长度超限流（> maxFileSize=1024B）：立即中断拒绝，不发起远程 S3 上传
        S3Client strictMockS3 = mock(S3Client.class);
        S3ObjectStorageClient strictClient = new S3ObjectStorageClient(props, strictMockS3, mockPresigner, 64);
        byte[] oversized = new byte[1025];
        assertThatThrownBy(() -> strictClient.putObject("docs/too-big.bin", new ByteArrayInputStream(oversized), -1L, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("超过上限");
        verifyNoInteractions(strictMockS3);
    }

    @Test
    void s3ClientFactoryShouldApplyConfiguredTimeouts() {
        StorageProperties props = createValidProperties();
        props.setTimeoutMs(12_000L);
        props.setConnectTimeoutMs(3_000L);
        props.setApiCallAttemptTimeoutMs(7_000L);
        props.setSocketTimeoutMs(6_000L);

        assertThat(props.resolveApiCallTimeout()).isEqualTo(Duration.ofSeconds(12));
        assertThat(props.resolveApiCallAttemptTimeout()).isEqualTo(Duration.ofSeconds(7));
        assertThat(props.resolveConnectTimeout()).isEqualTo(Duration.ofSeconds(3));
        assertThat(props.resolveSocketTimeout()).isEqualTo(Duration.ofSeconds(6));

        try (S3Client s3Client = S3ObjectStorageClient.createS3Client(props)) {
            assertThat(s3Client.serviceClientConfiguration().overrideConfiguration().apiCallTimeout())
                    .contains(Duration.ofSeconds(12));
            assertThat(s3Client.serviceClientConfiguration().overrideConfiguration().apiCallAttemptTimeout())
                    .contains(Duration.ofSeconds(7));
        }

        // timeout-ms 较小时，connect/attempt 超时自动钳制不超过总超时
        StorageProperties tightProps = createValidProperties();
        tightProps.setTimeoutMs(2_000L);
        tightProps.setConnectTimeoutMs(5_000L);
        tightProps.setApiCallAttemptTimeoutMs(0L);
        assertThat(tightProps.resolveConnectTimeout()).isEqualTo(Duration.ofSeconds(2));
        assertThat(tightProps.resolveApiCallAttemptTimeout()).isEqualTo(Duration.ofSeconds(2));
        assertThat(tightProps.resolveSocketTimeout()).isEqualTo(Duration.ofSeconds(2));

        // 负超时参数快速失败
        StorageProperties invalidProps = createValidProperties();
        invalidProps.setTimeoutMs(-1L);
        assertThatThrownBy(invalidProps::resolveApiCallTimeout).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void storageAutoConfigurationShouldManageIndependentS3BeansAndCloseLifecycle() {
        ApplicationContextRunner s3Runner = new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(StorageAutoConfiguration.class))
                .withPropertyValues(
                        "base.storage.enabled=true",
                        "base.storage.provider=s3",
                        "base.storage.internal-endpoint=http://127.0.0.1:9000",
                        "base.storage.public-endpoint=http://127.0.0.1:9000",
                        "base.storage.bucket=media-bucket",
                        "base.storage.access-key=minioadmin",
                        "base.storage.secret-key=dev-only-change-me",
                        "base.storage.timeout-ms=15000",
                        "base.storage.connect-timeout-ms=4000"
                );

        s3Runner.run(context -> {
            assertThat(context).hasSingleBean(S3Client.class);
            assertThat(context).hasSingleBean(S3Presigner.class);
            assertThat(context).hasSingleBean(ObjectStorageClient.class);
            assertThat(context.getBean(ObjectStorageClient.class)).isInstanceOf(S3ObjectStorageClient.class);

            BeanDefinition s3Def = context.getBeanFactory().getBeanDefinition("baseS3Client");
            BeanDefinition presignerDef = context.getBeanFactory().getBeanDefinition("baseS3Presigner");
            assertThat(s3Def.getDestroyMethodName()).isEqualTo("close");
            assertThat(presignerDef.getDestroyMethodName()).isEqualTo("close");

            S3Client s3Client = context.getBean(S3Client.class);
            assertThat(s3Client.serviceClientConfiguration().overrideConfiguration().apiCallTimeout())
                    .contains(Duration.ofSeconds(15));
        });

        // 验证容器关闭时自动调用自定义/独立托管的 S3Client 与 S3Presigner close()
        S3Client spyS3 = mock(S3Client.class);
        S3Presigner spyPresigner = mock(S3Presigner.class);
        s3Runner
                .withBean("customS3Client", S3Client.class, () -> spyS3, bd -> bd.setDestroyMethodName("close"))
                .withBean("customS3Presigner", S3Presigner.class, () -> spyPresigner, bd -> bd.setDestroyMethodName("close"))
                .run(context -> {
                    assertThat(context).hasSingleBean(ObjectStorageClient.class);
                    assertThat(context.getBean(S3Client.class)).isSameAs(spyS3);
                    assertThat(context.getBean(S3Presigner.class)).isSameAs(spyPresigner);
                });
        verify(spyS3).close();
        verify(spyPresigner).close();

        // noop 模式不初始化 S3Client / S3Presigner，且应用有界容量配置
        ApplicationContextRunner noopRunner = new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(StorageAutoConfiguration.class))
                .withPropertyValues(
                        "base.storage.enabled=true",
                        "base.storage.provider=noop",
                        "base.storage.public-base-url=http://127.0.0.1:9000/media-bucket",
                        "base.storage.noop-max-entries=16",
                        "base.storage.noop-max-object-bytes=1024",
                        "base.storage.noop-max-total-bytes=4096"
                );
        noopRunner.run(context -> {
            assertThat(context).doesNotHaveBean(S3Client.class);
            assertThat(context).doesNotHaveBean(S3Presigner.class);
            assertThat(context).hasSingleBean(NoopObjectStorageClient.class);
            NoopObjectStorageClient noop = context.getBean(NoopObjectStorageClient.class);
            assertThat(noop.getMaxEntries()).isEqualTo(16);
            assertThat(noop.getMaxObjectBytes()).isEqualTo(1024L);
            assertThat(noop.getMaxTotalBytes()).isEqualTo(4096L);
        });

        // 非法 provider 快速失败
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(StorageAutoConfiguration.class))
                .withPropertyValues(
                        "base.storage.enabled=true",
                        "base.storage.provider=unknown-provider"
                )
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void noopStorageClientShouldEnforceLruEntriesObjectLimitAndTotalBytesLimit() {
        NoopObjectStorageClient client = new NoopObjectStorageClient(
                "http://127.0.0.1:9000/media-bucket",
                3,
                10L,
                18L
        );

        // 1. 按 LRU 条目上限淘汰：写入 k1/k2/k3，访问 k1 刷新活跃度后写入 k4，应淘汰最久未访问的 k2
        client.putObject("k1", new byte[]{1, 2, 3, 4}, "application/octet-stream");
        client.putObject("k2", new byte[]{5, 6, 7, 8}, "application/octet-stream");
        client.putObject("k3", new byte[]{9, 10, 11, 12}, "application/octet-stream");
        assertThat(client.getStoredBytes("k1")).containsExactly(1, 2, 3, 4);

        client.putObject("k4", new byte[]{13, 14, 15, 16}, "application/octet-stream");
        assertThat(client.storedEntryCount()).isEqualTo(3);
        assertThat(client.getStoredBytes("k2")).isNull();
        assertThat(client.getStoredBytes("k1")).isNotNull();
        assertThat(client.getStoredBytes("k3")).isNotNull();
        assertThat(client.getStoredBytes("k4")).isNotNull();
        assertThat(client.storedTotalBytes()).isEqualTo(12L);

        // 2. 按总字节容量上限（18B）淘汰：写入 9B 新对象触发逐出最旧对象
        client.putObject("k5", new byte[9], "application/octet-stream");
        assertThat(client.storedTotalBytes()).isLessThanOrEqualTo(18L);
        assertThat(client.getStoredBytes("k5")).hasSize(9);

        // 3. 单对象超过 10B 上限（无论传正长度还是负长度）必须立即拒绝，且不污染现有缓存
        long bytesBeforeReject = client.storedTotalBytes();
        int countBeforeReject = client.storedEntryCount();
        assertThatThrownBy(() -> client.putObject("big1", new ByteArrayInputStream(new byte[11]), 11L, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("上限");
        assertThatThrownBy(() -> client.putObject("big2", new ByteArrayInputStream(new byte[11]), -1L, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("上限");
        assertThat(client.storedTotalBytes()).isEqualTo(bytesBeforeReject);
        assertThat(client.storedEntryCount()).isEqualTo(countBeforeReject);

        // 4. 删除对象准确回收统计字节数
        client.deleteObject("k5");
        assertThat(client.getStoredBytes("k5")).isNull();
        assertThat(client.storedTotalBytes()).isEqualTo(bytesBeforeReject - 9L);
    }

    @Test
    void presignPutResultShouldPreserveJsonSerializationContract() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        PresignPutResult withHeaders = new PresignPutResult(
                "https://media.local/upload",
                "PUT",
                "media/a.png",
                "https://cdn.local/media/a.png",
                Map.of("Content-Type", "image/png"),
                1760000000L
        );
        String json = mapper.writeValueAsString(withHeaders);
        assertThat(json)
                .contains("\"upload_url\":\"https://media.local/upload\"")
                .contains("\"method\":\"PUT\"")
                .contains("\"object_key\":\"media/a.png\"")
                .contains("\"public_url\":\"https://cdn.local/media/a.png\"")
                .contains("\"headers\":{\"Content-Type\":\"image/png\"}")
                .contains("\"expire_at\":1760000000");

        PresignPutResult emptyHeaders = new PresignPutResult(
                "https://media.local/upload",
                "PUT",
                "media/a.png",
                "https://cdn.local/media/a.png",
                Collections.emptyMap(),
                1760000000L
        );
        assertThat(mapper.writeValueAsString(emptyHeaders)).doesNotContain("\"headers\"");
    }

    private static StorageProperties createValidProperties() {
        StorageProperties props = new StorageProperties();
        props.setInternalEndpoint("http://127.0.0.1:9000");
        props.setPublicEndpoint("http://127.0.0.1:9000");
        props.setPublicBaseUrl("http://127.0.0.1:9000/media-bucket");
        props.setBucket("media-bucket");
        props.setRegion("us-east-1");
        props.setAccessKey("minioadmin");
        props.setSecretKey("dev-only-change-me");
        props.setPathStyleAccess(true);
        return props;
    }
}
