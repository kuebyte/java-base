package io.github.kuebyte.base.storage.autoconfigure;

import io.github.kuebyte.base.storage.NoopObjectStorageClient;
import io.github.kuebyte.base.storage.ObjectStorageClient;
import io.github.kuebyte.base.storage.S3ObjectStorageClient;
import io.github.kuebyte.base.storage.StorageProperties;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.type.AnnotatedTypeMetadata;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.util.Locale;

/**
 * 对象存储客户端自动装配：当 {@code base.storage.enabled=true} 时按 provider 装配 S3/MinIO 或有界 Noop 实现。
 * <p>
 * 在 S3/MinIO 模式下，{@link S3Client} 与 {@link S3Presigner} 作为独立 Spring Bean 托管，
 * 容器停机时自动调用各自 {@code close()} 优雅关闭底层连接池与签名资源。
 */
@AutoConfiguration
@EnableConfigurationProperties(StorageProperties.class)
@ConditionalOnProperty(prefix = "base.storage", name = "enabled", havingValue = "true")
public class StorageAutoConfiguration {

    @Configuration(proxyBeanMethods = false)
    @Conditional(S3ProviderCondition.class)
    static class S3StorageConfiguration {

        @Bean(destroyMethod = "close")
        @ConditionalOnMissingBean({S3Client.class, ObjectStorageClient.class})
        public S3Client baseS3Client(StorageProperties properties) {
            return S3ObjectStorageClient.createS3Client(properties);
        }

        @Bean(destroyMethod = "close")
        @ConditionalOnMissingBean({S3Presigner.class, ObjectStorageClient.class})
        public S3Presigner baseS3Presigner(StorageProperties properties) {
            return S3ObjectStorageClient.createS3Presigner(properties);
        }

        @Bean
        @ConditionalOnMissingBean(ObjectStorageClient.class)
        public ObjectStorageClient baseS3ObjectStorageClient(
                StorageProperties properties,
                S3Client s3Client,
                S3Presigner s3Presigner
        ) {
            return new S3ObjectStorageClient(properties, s3Client, s3Presigner);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @Conditional(NoopProviderCondition.class)
    static class NoopStorageConfiguration {

        @Bean
        @ConditionalOnMissingBean(ObjectStorageClient.class)
        public ObjectStorageClient baseNoopObjectStorageClient(StorageProperties properties) {
            return new NoopObjectStorageClient(properties);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @Conditional(UnsupportedProviderCondition.class)
    static class UnsupportedStorageProviderConfiguration {

        @Bean
        @ConditionalOnMissingBean(ObjectStorageClient.class)
        public ObjectStorageClient unsupportedObjectStorageClient(StorageProperties properties) {
            throw new IllegalArgumentException("不支持的对象存储 provider: " + properties.getProvider());
        }
    }

    private static String resolveNormalizedProvider(ConditionContext context) {
        String raw = context.getEnvironment().getProperty("base.storage.provider", "s3");
        return raw != null ? raw.trim().toLowerCase(Locale.ROOT) : "s3";
    }

    static final class S3ProviderCondition implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            String provider = resolveNormalizedProvider(context);
            return provider.isEmpty() || "s3".equals(provider) || "minio".equals(provider);
        }
    }

    static final class NoopProviderCondition implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return "noop".equals(resolveNormalizedProvider(context));
        }
    }

    static final class UnsupportedProviderCondition implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            String provider = resolveNormalizedProvider(context);
            return !provider.isEmpty()
                    && !"s3".equals(provider)
                    && !"minio".equals(provider)
                    && !"noop".equals(provider);
        }
    }
}
