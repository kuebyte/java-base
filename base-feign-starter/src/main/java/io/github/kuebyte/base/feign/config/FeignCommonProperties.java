package io.github.kuebyte.base.feign.config;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * OpenFeign 公共基础设施配置属性（绑定前缀 {@code base.feign}）。
 */
@Data
@Validated
@ConfigurationProperties(prefix = "base.feign")
public class FeignCommonProperties {

    /**
     * 是否启用 OpenFeign 公共拦截器与解码器自动装配
     */
    private boolean enabled = true;

    /**
     * 内部微服务调用共享令牌（对应通用请求头 {@code X-Internal-Token}；留空时自动回退读取 {@code base.security.internal-token}）
     */
    private String internalToken = "";

    /**
     * 当前调用方服务名（配置非空时自动补充服务名请求头与服务令牌请求头）
     */
    private String serviceName = "";

    /**
     * 当前调用方服务独立凭证（留空且 {@code serviceName} 非空时回退使用 {@code internalToken}）
     */
    private String serviceToken = "";

    /**
     * 自定义服务名请求头名称（留空时回退读取 {@code base.security.service-name-header}，默认 {@code X-Service-Name}）
     */
    private String serviceNameHeader = "";

    /**
     * 自定义服务令牌请求头名称（留空时回退读取 {@code base.security.service-token-header}，默认 {@code X-Service-Token}）
     */
    private String serviceTokenHeader = "";

    /**
     * 是否自动透传当前用户上下文或当前 Servlet 请求中的 {@code Authorization} 请求头
     */
    private boolean propagateAuthorization = true;

    /**
     * 是否自动透传 {@code X-Space-Id} 请求头
     */
    private boolean propagateSpaceId = true;

    /**
     * 是否自动透传 {@code X-User-Id} 请求头
     */
    private boolean propagateUserId = true;

    /**
     * 是否自动透传 {@code X-Trace-Id} / {@code X-Request-Id} / {@code traceparent} 链路追踪请求头
     */
    private boolean propagateTraceHeaders = true;

    /**
     * 是否强制关闭 HttpClient5 自动跟随 3xx 重定向，防止敏感 Token 或 Cookie 跨跳泄露（默认开启禁用重定向）
     */
    private boolean disableRedirects = true;

    /**
     * 是否强制绕过 OS/JVM 系统代理（{@code ProxySelector} / {@code http.proxyHost}），确保内部微服务 OpenFeign 直连目标实例，
     * 防止代理断链引发 {@code NoHttpResponseException} 或泄露内部认证头（默认开启）
     */
    private boolean bypassSystemProxy = true;

    /**
     * ErrorDecoder 读取下游错误响应体的最大字节数上限（防止下游返回超大错误页导致内存膨胀）
     */
    @Min(256)
    @Max(65536)
    private int maxErrorBodyBytes = 4096;
}
