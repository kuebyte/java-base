package io.github.kuebyte.base.security.config;

import io.github.kuebyte.base.security.internal.SecurityHeaders;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 统一安全与认证公共配置属性（绑定前缀 {@code base.security}）。
 */
@Data
@Validated
@ConfigurationProperties(prefix = "base.security")
public class SecurityProperties {

    /**
     * HS256 JWT 签发与验签配置
     */
    @Valid
    @NotNull
    private JwtProperties jwt = new JwtProperties();

    /**
     * 内部微服务共享调用令牌（对应通用请求头 {@code X-Internal-Token}）
     */
    private String internalToken = "";

    /**
     * 多服务凭证模式下的调用方服务名请求头名称（默认 {@code X-Service-Name}，支持业务自定义头名）
     */
    private String serviceNameHeader = SecurityHeaders.HEADER_SERVICE_NAME;

    /**
     * 多服务凭证模式下的调用方服务令牌请求头名称（默认 {@code X-Service-Token}，支持业务自定义头名）
     */
    private String serviceTokenHeader = SecurityHeaders.HEADER_SERVICE_TOKEN;

    /**
     * 多服务独立调用凭证表（键为服务名，值为对应服务调用令牌）
     */
    private Map<String, String> serviceCredentials = new LinkedHashMap<>();

    /**
     * 服务名别名归一化映射（键为旧别名，值为规范服务名，默认为空）
     */
    private Map<String, String> serviceAliases = new LinkedHashMap<>();

    /**
     * 是否自动注册 Servlet {@code UserContextCleanupFilter} 以在请求结束时清理 {@code ThreadLocal}
     */
    private boolean registerCleanupFilter = true;

    /**
     * JWT 签发与本地验签配置段。
     */
    @Data
    public static class JwtProperties {

        /**
         * HS256 签名密钥（非空配置时强制要求 UTF-8 长度不少于 32 字节）
         */
        private String secret = "";

        /**
         * 期望的 JWT 签发者（iss 声明；留空表示签发时不写入、验签时不限制签发者）
         */
        private String issuer = "";

        /**
         * 默认 Access Token 有效期
         */
        @NotNull
        private Duration accessTtl = Duration.ofHours(24);

        /**
         * 默认 Refresh Token 有效期
         */
        @NotNull
        private Duration refreshTtl = Duration.ofDays(7);

        /**
         * {@code nbf} 生效时间允许的时钟偏移秒数
         */
        @Min(0)
        private long clockSkewSeconds = 5L;

        /**
         * Redis JWT 黑名单键前缀（可按业务覆盖）
         */
        private String blacklistKeyPrefix = "jwt:blacklist:";
    }
}
