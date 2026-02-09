package io.github.kuebyte.base.security.internal;

import io.github.kuebyte.base.core.exception.BusinessException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 内部微服务调用凭证校验器：
 * <ul>
 *     <li>统一使用 {@link MessageDigest#isEqual(byte[], byte[])} 执行恒定时间比对，防御时序侧信道攻击；</li>
 *     <li>同时支持单一共享令牌（通用头 {@code X-Internal-Token}）与多服务独立凭证（默认 {@code X-Service-Name} /
 *     {@code X-Service-Token}，支持通过配置自定义服务头名）；</li>
 *     <li>支持通过 {@code serviceAliases} 配置服务名别名归一化映射。</li>
 * </ul>
 */
public class InternalTokenValidator {

    private final String sharedInternalToken;
    private final Map<String, String> serviceCredentials;
    private final Map<String, String> serviceAliases;
    private final String serviceNameHeader;
    private final String serviceTokenHeader;

    public InternalTokenValidator(String sharedInternalToken) {
        this(sharedInternalToken, Collections.emptyMap(), Collections.emptyMap());
    }

    public InternalTokenValidator(String sharedInternalToken, Map<String, String> serviceCredentials) {
        this(sharedInternalToken, serviceCredentials, Collections.emptyMap());
    }

    public InternalTokenValidator(
            String sharedInternalToken,
            Map<String, String> serviceCredentials,
            Map<String, String> serviceAliases
    ) {
        this(
                sharedInternalToken,
                serviceCredentials,
                serviceAliases,
                SecurityHeaders.HEADER_SERVICE_NAME,
                SecurityHeaders.HEADER_SERVICE_TOKEN
        );
    }

    public InternalTokenValidator(
            String sharedInternalToken,
            Map<String, String> serviceCredentials,
            Map<String, String> serviceAliases,
            String serviceNameHeader,
            String serviceTokenHeader
    ) {
        this.sharedInternalToken = normalizeToken(sharedInternalToken);
        this.serviceAliases = buildAliasMap(serviceAliases);
        this.serviceCredentials = buildCredentialMap(serviceCredentials, this.serviceAliases);
        this.serviceNameHeader = normalizeHeaderName(serviceNameHeader, SecurityHeaders.HEADER_SERVICE_NAME);
        this.serviceTokenHeader = normalizeHeaderName(serviceTokenHeader, SecurityHeaders.HEADER_SERVICE_TOKEN);
    }

    /**
     * 获取当前配置的服务名请求头名称（默认 {@code X-Service-Name}）。
     */
    public String getServiceNameHeader() {
        return serviceNameHeader;
    }

    /**
     * 获取当前配置的服务令牌请求头名称（默认 {@code X-Service-Token}）。
     */
    public String getServiceTokenHeader() {
        return serviceTokenHeader;
    }

    /**
     * 恒定时间比较两个非空字符串（UTF-8 字节级）。
     */
    public static boolean constantTimeEquals(String expected, String actual) {
        if (expected == null || actual == null) {
            return false;
        }
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                actual.getBytes(StandardCharsets.UTF_8)
        );
    }

    /**
     * 归一化调用方服务名（应用已配置的别名映射）。
     */
    public String normalizeServiceName(String rawServiceName) {
        if (rawServiceName == null) {
            return "";
        }
        String trimmed = rawServiceName.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        String mapped = serviceAliases.get(trimmed.toLowerCase(Locale.ROOT));
        return mapped != null ? mapped : trimmed;
    }

    /**
     * 是否已配置有效的单一共享内部令牌。
     */
    public boolean hasSharedInternalToken() {
        return !sharedInternalToken.isEmpty();
    }

    /**
     * 校验单一共享内部令牌（对应 {@code X-Internal-Token}），未配置或令牌不匹配均返回 {@code false}。
     */
    public boolean isValidToken(String actualToken) {
        String normalizedActual = normalizeToken(actualToken);
        if (sharedInternalToken.isEmpty() || normalizedActual.isEmpty()) {
            return false;
        }
        return constantTimeEquals(sharedInternalToken, normalizedActual);
    }

    /**
     * 强校验单一共享内部令牌，校验失败抛出 401 {@link BusinessException}。
     */
    public void requireValidToken(String actualToken) {
        if (sharedInternalToken.isEmpty()) {
            throw BusinessException.unauthorized("服务端未配置内部调用令牌");
        }
        if (!isValidToken(actualToken)) {
            throw BusinessException.unauthorized("内部服务调用令牌无效");
        }
    }

    /**
     * 校验多服务调用凭证（对应自定义服务名头与服务令牌头）。
     * <p>
     * 仅匹配 {@code serviceCredentials} 中对应归一化服务名的专属凭证，不隐式放行未知服务名（遵循最小权限原则）。
     */
    public boolean isValidServiceCredential(String serviceName, String serviceToken) {
        String normalizedName = normalizeServiceName(serviceName);
        String normalizedToken = normalizeToken(serviceToken);
        if (normalizedName.isEmpty() || normalizedToken.isEmpty()) {
            return false;
        }
        String expected = serviceCredentials.get(normalizedName);
        if (expected == null || expected.isEmpty()) {
            return false;
        }
        return constantTimeEquals(expected, normalizedToken);
    }

    /**
     * 强校验多服务调用凭证，通过后返回归一化后的服务名；缺失请求头抛出 401，凭证不匹配抛出 403。
     */
    public String requireValidServiceCredential(String serviceName, String serviceToken) {
        String normalizedName = normalizeServiceName(serviceName);
        String normalizedToken = normalizeToken(serviceToken);
        if (normalizedName.isEmpty() || normalizedToken.isEmpty()) {
            throw BusinessException.unauthorized("缺少内部服务认证请求头");
        }
        String expected = serviceCredentials.get(normalizedName);
        if (expected == null || expected.isEmpty() || !constantTimeEquals(expected, normalizedToken)) {
            throw BusinessException.forbidden("内部服务凭证无效");
        }
        return normalizedName;
    }

    private static String normalizeToken(String raw) {
        return (raw == null) ? "" : raw.trim();
    }

    private static String normalizeHeaderName(String rawHeader, String fallback) {
        if (rawHeader == null || rawHeader.isBlank()) {
            return fallback;
        }
        return rawHeader.trim();
    }

    private static Map<String, String> buildAliasMap(Map<String, String> rawAliases) {
        Map<String, String> map = new LinkedHashMap<>();
        if (rawAliases != null) {
            for (Map.Entry<String, String> entry : rawAliases.entrySet()) {
                if (entry.getKey() != null && !entry.getKey().isBlank()
                        && entry.getValue() != null && !entry.getValue().isBlank()) {
                    map.put(entry.getKey().trim().toLowerCase(Locale.ROOT), entry.getValue().trim());
                }
            }
        }
        return Collections.unmodifiableMap(map);
    }

    private static Map<String, String> buildCredentialMap(
            Map<String, String> rawCredentials,
            Map<String, String> aliases
    ) {
        Map<String, String> map = new LinkedHashMap<>();
        if (rawCredentials != null) {
            for (Map.Entry<String, String> entry : rawCredentials.entrySet()) {
                if (entry.getKey() == null || entry.getKey().isBlank()
                        || entry.getValue() == null || entry.getValue().isBlank()) {
                    continue;
                }
                String trimmedKey = entry.getKey().trim();
                String normalizedKey = aliases.getOrDefault(trimmedKey.toLowerCase(Locale.ROOT), trimmedKey);
                map.put(normalizedKey, entry.getValue().trim());
            }
        }
        return Collections.unmodifiableMap(map);
    }
}
