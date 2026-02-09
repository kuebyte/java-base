package io.github.kuebyte.base.security.internal;

/**
 * 统一安全与认证相关通用 HTTP 请求头常量定义。
 * <p>
 * 服务间凭证头默认采用通用的 {@code X-Service-Name} / {@code X-Service-Token}，
 * 业务侧可通过配置属性自定义兼容头名。
 */
public final class SecurityHeaders {

    /**
     * 标准 Bearer 认证请求头
     */
    public static final String HEADER_AUTHORIZATION = "Authorization";

    /**
     * 当前业务空间标识请求头
     */
    public static final String HEADER_SPACE_ID = "X-Space-Id";

    /**
     * 上游透传用户 ID 请求头
     */
    public static final String HEADER_USER_ID = "X-User-Id";

    /**
     * 内部微服务调用共享令牌通用请求头
     */
    public static final String HEADER_INTERNAL_TOKEN = "X-Internal-Token";

    /**
     * 多服务凭证模式下的默认调用方服务名请求头
     */
    public static final String HEADER_SERVICE_NAME = "X-Service-Name";

    /**
     * 多服务凭证模式下的默认调用方服务令牌请求头
     */
    public static final String HEADER_SERVICE_TOKEN = "X-Service-Token";

    /**
     * Bearer 认证方案标准前缀
     */
    public static final String BEARER_PREFIX = "Bearer ";

    private SecurityHeaders() {
    }
}
