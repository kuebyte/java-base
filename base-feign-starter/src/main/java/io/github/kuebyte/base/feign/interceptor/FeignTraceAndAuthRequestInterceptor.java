package io.github.kuebyte.base.feign.interceptor;

import feign.RequestInterceptor;
import feign.RequestTemplate;
import io.github.kuebyte.base.core.trace.TraceConstants;
import io.github.kuebyte.base.core.trace.TraceContext;
import io.github.kuebyte.base.feign.config.FeignCommonProperties;
import io.github.kuebyte.base.security.config.SecurityProperties;
import io.github.kuebyte.base.security.context.UserContext;
import io.github.kuebyte.base.security.context.UserContextHolder;
import io.github.kuebyte.base.security.internal.SecurityHeaders;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.util.ClassUtils;
import org.springframework.util.StringUtils;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.Collection;
import java.util.Map;

/**
 * OpenFeign 统一链路追踪与鉴权透传拦截器：
 * <ul>
 *     <li>自动透传 {@code X-Trace-Id}、{@code X-Request-Id}、{@code traceparent}；</li>
 *     <li>优先从 {@link UserContextHolder}、兜底从当前 Servlet 请求透传 {@code Authorization}、{@code X-Space-Id}、{@code X-User-Id}；</li>
 *     <li>自动注入内部服务调用令牌 {@code X-Internal-Token} 及可选服务身份头（默认 {@code X-Service-Name} / {@code X-Service-Token}，支持自定义头名）；</li>
 *     <li>严格遵守“不覆盖”原则：若 Feign 接口方法通过 {@code @RequestHeader} 显式指定了同名请求头，则保留调用方显式传入的值。</li>
 * </ul>
 */
public class FeignTraceAndAuthRequestInterceptor implements RequestInterceptor {

    private static final boolean SERVLET_REQUEST_CONTEXT_PRESENT =
            ClassUtils.isPresent("org.springframework.web.context.request.ServletRequestAttributes",
                    FeignTraceAndAuthRequestInterceptor.class.getClassLoader())
                    && ClassUtils.isPresent("jakarta.servlet.http.HttpServletRequest",
                    FeignTraceAndAuthRequestInterceptor.class.getClassLoader());

    private final FeignCommonProperties properties;
    private final SecurityProperties securityProperties;

    public FeignTraceAndAuthRequestInterceptor(FeignCommonProperties properties) {
        this(properties, null);
    }

    public FeignTraceAndAuthRequestInterceptor(
            FeignCommonProperties properties,
            SecurityProperties securityProperties
    ) {
        this.properties = properties != null ? properties : new FeignCommonProperties();
        this.securityProperties = securityProperties;
    }

    @Override
    public void apply(RequestTemplate template) {
        if (template == null) {
            return;
        }
        if (properties.isPropagateTraceHeaders()) {
            propagateTraceHeaders(template);
        }
        propagateUserContextHeaders(template);
        injectInternalServiceHeaders(template);
    }

    private void propagateTraceHeaders(RequestTemplate template) {
        String traceId = firstNonBlank(TraceContext.currentTraceId(),
                currentServletHeader(TraceConstants.HEADER_X_TRACE_ID));
        String spanId = TraceContext.currentSpanId();
        String requestId = firstNonBlank(TraceContext.currentRequestId(),
                currentServletHeader(TraceConstants.HEADER_X_REQUEST_ID),
                traceId);
        String traceparent = firstNonBlank(
                currentServletHeader(TraceConstants.HEADER_TRACEPARENT),
                TraceContext.formatTraceparent(traceId, spanId)
        );

        setHeaderIfAbsent(template, TraceConstants.HEADER_X_TRACE_ID, traceId);
        setHeaderIfAbsent(template, TraceConstants.HEADER_X_REQUEST_ID, requestId);
        setHeaderIfAbsent(template, TraceConstants.HEADER_TRACEPARENT, traceparent);
    }

    private void propagateUserContextHeaders(RequestTemplate template) {
        UserContext userContext = UserContextHolder.get();

        if (properties.isPropagateAuthorization()) {
            String authorization = firstNonBlank(
                    userContext != null ? userContext.getRawAuthorization() : null,
                    currentServletHeader(SecurityHeaders.HEADER_AUTHORIZATION)
            );
            setHeaderIfAbsent(template, SecurityHeaders.HEADER_AUTHORIZATION, authorization);
        }

        if (properties.isPropagateSpaceId()) {
            String spaceId = firstNonBlank(
                    (userContext != null && userContext.getSpaceId() != null && userContext.getSpaceId() > 0L)
                            ? Long.toString(userContext.getSpaceId()) : null,
                    currentServletHeader(SecurityHeaders.HEADER_SPACE_ID)
            );
            setHeaderIfAbsent(template, SecurityHeaders.HEADER_SPACE_ID, spaceId);
        }

        if (properties.isPropagateUserId()) {
            String userId = firstNonBlank(
                    (userContext != null && userContext.getUserId() != null && userContext.getUserId() > 0L)
                            ? Long.toString(userContext.getUserId()) : null,
                    currentServletHeader(SecurityHeaders.HEADER_USER_ID)
            );
            setHeaderIfAbsent(template, SecurityHeaders.HEADER_USER_ID, userId);
        }
    }

    private void injectInternalServiceHeaders(RequestTemplate template) {
        String effectiveInternalToken = resolveEffectiveInternalToken();
        setHeaderIfAbsent(template, SecurityHeaders.HEADER_INTERNAL_TOKEN, effectiveInternalToken);

        String serviceName = trimToNull(properties.getServiceName());
        if (serviceName != null) {
            String serviceNameHeader = resolveEffectiveServiceNameHeader();
            String serviceTokenHeader = resolveEffectiveServiceTokenHeader();
            setHeaderIfAbsent(template, serviceNameHeader, serviceName);
            String effectiveServiceToken = firstNonBlank(properties.getServiceToken(), effectiveInternalToken);
            setHeaderIfAbsent(template, serviceTokenHeader, effectiveServiceToken);
        }
    }

    private String resolveEffectiveInternalToken() {
        String feignToken = trimToNull(properties.getInternalToken());
        if (feignToken != null) {
            return feignToken;
        }
        if (securityProperties != null) {
            return trimToNull(securityProperties.getInternalToken());
        }
        return null;
    }

    private String resolveEffectiveServiceNameHeader() {
        return firstNonBlank(
                properties.getServiceNameHeader(),
                securityProperties != null ? securityProperties.getServiceNameHeader() : null,
                SecurityHeaders.HEADER_SERVICE_NAME
        );
    }

    private String resolveEffectiveServiceTokenHeader() {
        return firstNonBlank(
                properties.getServiceTokenHeader(),
                securityProperties != null ? securityProperties.getServiceTokenHeader() : null,
                SecurityHeaders.HEADER_SERVICE_TOKEN
        );
    }

    /**
     * 仅在请求模板尚未声明该请求头（忽略大小写）且值非空时写入，避免覆盖接口方法显式传入的 Header。
     */
    private static void setHeaderIfAbsent(RequestTemplate template, String headerName, String value) {
        if (!StringUtils.hasText(value) || hasHeaderIgnoreCase(template, headerName)) {
            return;
        }
        template.header(headerName, value.trim());
    }

    private static boolean hasHeaderIgnoreCase(RequestTemplate template, String targetName) {
        Map<String, Collection<String>> headers = template.headers();
        if (headers == null || headers.isEmpty()) {
            return false;
        }
        for (Map.Entry<String, Collection<String>> entry : headers.entrySet()) {
            if (targetName.equalsIgnoreCase(entry.getKey())
                    && entry.getValue() != null
                    && !entry.getValue().isEmpty()) {
                for (String item : entry.getValue()) {
                    if (StringUtils.hasText(item)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static String currentServletHeader(String headerName) {
        if (!SERVLET_REQUEST_CONTEXT_PRESENT) {
            return null;
        }
        return ServletHeaderReader.readHeader(headerName);
    }

    private static String firstNonBlank(String... candidates) {
        if (candidates == null) {
            return null;
        }
        for (String candidate : candidates) {
            String trimmed = trimToNull(candidate);
            if (trimmed != null) {
                return trimmed;
            }
        }
        return null;
    }

    private static String trimToNull(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /**
     * 独立静态内部类隔离 Servlet API 类引用，确保非 Web 环境中不触发 {@link NoClassDefFoundError}。
     */
    private static final class ServletHeaderReader {

        private static String readHeader(String headerName) {
            RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
            if (attributes instanceof ServletRequestAttributes servletAttributes) {
                HttpServletRequest request = servletAttributes.getRequest();
                if (request != null) {
                    return request.getHeader(headerName);
                }
            }
            return null;
        }
    }
}
