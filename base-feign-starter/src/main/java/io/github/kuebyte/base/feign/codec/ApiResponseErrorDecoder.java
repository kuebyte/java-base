package io.github.kuebyte.base.feign.codec;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import feign.Response;
import feign.codec.ErrorDecoder;
import io.github.kuebyte.base.core.exception.ErrorCode;
import io.github.kuebyte.base.feign.exception.FeignDownstreamException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.util.StringUtils;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * OpenFeign 统一错误解码器：
 * <ul>
 *     <li>安全读取有界长度的下游响应体，尝试解析标准 {@code {code, message, reason}} 错误信封；</li>
 *     <li>准确映射为 {@link FeignDownstreamException}（{@code BusinessException} 子类），保留下游状态码与业务语义；</li>
 *     <li>严禁吞掉错误，也严禁将可能含敏感信息的原始响应正文直接打入日志或对外回显。</li>
 * </ul>
 */
public class ApiResponseErrorDecoder implements ErrorDecoder {

    private static final Logger log = LoggerFactory.getLogger(ApiResponseErrorDecoder.class);
    private static final int DEFAULT_MAX_BODY_BYTES = 4096;

    private final ObjectMapper objectMapper;
    private final int maxErrorBodyBytes;

    public ApiResponseErrorDecoder(ObjectMapper objectMapper) {
        this(objectMapper, DEFAULT_MAX_BODY_BYTES);
    }

    public ApiResponseErrorDecoder(ObjectMapper objectMapper, int maxErrorBodyBytes) {
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
        this.maxErrorBodyBytes = Math.max(256, maxErrorBodyBytes);
    }

    @Override
    public Exception decode(String methodKey, Response response) {
        int downstreamStatus = response != null ? response.status() : ErrorCode.SERVICE_UNAVAILABLE.getHttpStatus();
        ErrorCode fallbackError = mapHttpStatusToErrorCode(downstreamStatus);
        int resolvedHttpStatus = normalizeHttpStatus(downstreamStatus, fallbackError);

        ParsedEnvelope parsed = parseEnvelopeSafely(response);
        int resolvedCode = (parsed.code() != null && parsed.code() != 0)
                ? parsed.code()
                : fallbackError.getCode();
        String resolvedMessage = StringUtils.hasText(parsed.message())
                ? parsed.message()
                : fallbackError.getMessage();
        String resolvedReason = StringUtils.hasText(parsed.reason())
                ? parsed.reason()
                : defaultReasonForStatus(downstreamStatus);

        // 仅记录结构化元信息，严禁输出原始响应正文，防止泄露凭据、用户信息或大段 HTML
        if (downstreamStatus >= 500) {
            log.warn("OpenFeign 下游服务端异常: methodKey={}, status={}, code={}, reason={}",
                    methodKey, downstreamStatus, resolvedCode, resolvedReason);
        } else {
            log.debug("OpenFeign 下游返回业务/客户端错误: methodKey={}, status={}, code={}, reason={}",
                    methodKey, downstreamStatus, resolvedCode, resolvedReason);
        }

        return new FeignDownstreamException(
                methodKey,
                downstreamStatus,
                resolvedHttpStatus,
                resolvedCode,
                resolvedMessage,
                resolvedReason
        );
    }

    private ParsedEnvelope parseEnvelopeSafely(Response response) {
        if (response == null || response.body() == null) {
            return ParsedEnvelope.EMPTY;
        }
        byte[] rawBytes;
        try (InputStream in = response.body().asInputStream()) {
            if (in == null) {
                return ParsedEnvelope.EMPTY;
            }
            rawBytes = readBounded(in, maxErrorBodyBytes);
        } catch (IOException ex) {
            log.debug("读取 OpenFeign 错误响应流失败: status={}, error={}", response.status(), ex.getMessage());
            return ParsedEnvelope.EMPTY;
        }

        if (rawBytes.length == 0) {
            return ParsedEnvelope.EMPTY;
        }

        String text = new String(rawBytes, StandardCharsets.UTF_8).trim();
        if (!text.startsWith("{")) {
            return ParsedEnvelope.EMPTY;
        }

        try {
            JsonNode root = objectMapper.readTree(text);
            if (root == null || !root.isObject()) {
                return ParsedEnvelope.EMPTY;
            }
            Integer code = extractInteger(root, "code");
            String message = firstNonBlank(
                    extractText(root, "message"),
                    extractText(root, "msg")
            );
            String reason = firstNonBlank(
                    extractText(root, "reason"),
                    extractText(root, "error")
            );
            return new ParsedEnvelope(code, message, reason);
        } catch (Exception ex) {
            log.debug("解析 OpenFeign 错误 JSON 信封失败，回退按 HTTP 状态码映射: status={}", response.status());
            return ParsedEnvelope.EMPTY;
        }
    }

    private static byte[] readBounded(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxBytes, 1024));
        byte[] buffer = new byte[512];
        int remaining = maxBytes;
        while (remaining > 0) {
            int read = in.read(buffer, 0, Math.min(buffer.length, remaining));
            if (read < 0) {
                break;
            }
            out.write(buffer, 0, read);
            remaining -= read;
        }
        return out.toByteArray();
    }

    private static Integer extractInteger(JsonNode root, String fieldName) {
        JsonNode node = root.get(fieldName);
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isIntegralNumber()) {
            return node.asInt();
        }
        if (node.isTextual()) {
            String text = node.asText().trim();
            if (!text.isEmpty()) {
                try {
                    return Integer.parseInt(text);
                } catch (NumberFormatException ignored) {
                    return null;
                }
            }
        }
        return null;
    }

    private static String extractText(JsonNode root, String fieldName) {
        JsonNode node = root.get(fieldName);
        if (node == null || node.isNull() || !node.isValueNode()) {
            return null;
        }
        String text = node.asText();
        return StringUtils.hasText(text) ? text.trim() : null;
    }

    private static String firstNonBlank(String first, String second) {
        if (StringUtils.hasText(first)) {
            return first;
        }
        return StringUtils.hasText(second) ? second : null;
    }

    private static int normalizeHttpStatus(int downstreamStatus, ErrorCode fallback) {
        if (downstreamStatus >= 400 && downstreamStatus <= 599) {
            return downstreamStatus;
        }
        return fallback.getHttpStatus();
    }

    private static ErrorCode mapHttpStatusToErrorCode(int status) {
        return switch (status) {
            case 400, 422 -> ErrorCode.BAD_REQUEST;
            case 401 -> ErrorCode.UNAUTHORIZED;
            case 403 -> ErrorCode.FORBIDDEN;
            case 404 -> ErrorCode.NOT_FOUND;
            case 409 -> ErrorCode.CONFLICT;
            case 429 -> ErrorCode.TOO_MANY_REQUESTS;
            case 502, 503, 504 -> ErrorCode.SERVICE_UNAVAILABLE;
            default -> (status >= 400 && status < 500) ? ErrorCode.BAD_REQUEST : ErrorCode.INTERNAL_ERROR;
        };
    }

    private static String defaultReasonForStatus(int status) {
        return switch (status) {
            case 400, 422 -> "bad_request";
            case 401 -> "unauthorized";
            case 403 -> "forbidden";
            case 404 -> "not_found";
            case 409 -> "conflict";
            case 429 -> "rate_limited";
            case 502, 503, 504 -> "downstream_unavailable";
            default -> (status >= 400 && status < 500) ? "downstream_client_error" : "downstream_error";
        };
    }

    private record ParsedEnvelope(Integer code, String message, String reason) {
        private static final ParsedEnvelope EMPTY = new ParsedEnvelope(null, null, null);
    }
}
