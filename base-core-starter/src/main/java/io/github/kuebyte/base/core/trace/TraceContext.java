package io.github.kuebyte.base.core.trace;

import org.slf4j.MDC;

import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 链路追踪上下文工具：负责解析 W3C traceparent、生成随机 traceId 及读写 SLF4J MDC。
 */
public final class TraceContext {

    /**
     * W3C traceparent 标准格式：version(2hex)-traceId(32hex)-parentId(16hex)-flags(2hex)
     */
    private static final Pattern TRACEPARENT_PATTERN = Pattern.compile(
            "^([0-9a-fA-F]{2})-([0-9a-fA-F]{32})-([0-9a-fA-F]{16})-([0-9a-fA-F]{2})$"
    );

    private static final String ALL_ZERO_TRACE_ID = "00000000000000000000000000000000";
    private static final String ALL_ZERO_SPAN_ID = "0000000000000000";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final HexFormat HEX = HexFormat.of();

    private TraceContext() {
    }

    /**
     * 表示解析后的 W3C traceparent 信息。
     */
    public record TraceParent(String version, String traceId, String spanId, String traceFlags) {
    }

    /**
     * 表示当前活动追踪 Span 的核心标识对（traceId 与 spanId）。
     */
    public record TraceSpan(String traceId, String spanId) {
    }

    /**
     * 解析 W3C traceparent 请求头；格式不合法或全 0 ID 返回 null。
     */
    public static TraceParent parseTraceparent(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        Matcher matcher = TRACEPARENT_PATTERN.matcher(raw.trim());
        if (!matcher.matches()) {
            return null;
        }
        String version = matcher.group(1).toLowerCase();
        String traceId = matcher.group(2).toLowerCase();
        String spanId = matcher.group(3).toLowerCase();
        String flags = matcher.group(4).toLowerCase();
        if ("ff".equals(version) || !isValidTraceId(traceId) || !isValidSpanId(spanId)) {
            return null;
        }
        return new TraceParent(version, traceId, spanId, flags);
    }

    /**
     * 校验 traceId 非空白且非全 0 无效占位值。
     */
    public static boolean isValidTraceId(String traceId) {
        if (traceId == null || traceId.isBlank()) {
            return false;
        }
        return !ALL_ZERO_TRACE_ID.equalsIgnoreCase(traceId.trim());
    }

    /**
     * 校验 spanId 非空白且非全 0 无效占位值。
     */
    public static boolean isValidSpanId(String spanId) {
        if (spanId == null || spanId.isBlank()) {
            return false;
        }
        return !ALL_ZERO_SPAN_ID.equalsIgnoreCase(spanId.trim());
    }

    /**
     * 生成 32 位十六进制随机 traceId（128 bit）。
     */
    public static String generateTraceId() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        return HEX.formatHex(bytes);
    }

    /**
     * 生成 16 位十六进制随机 spanId（64 bit）。
     */
    public static String generateSpanId() {
        byte[] bytes = new byte[8];
        RANDOM.nextBytes(bytes);
        return HEX.formatHex(bytes);
    }

    /**
     * 构造 W3C traceparent 头文本。
     */
    public static String formatTraceparent(String traceId, String spanId) {
        if (traceId == null || traceId.length() != 32 || spanId == null || spanId.length() != 16) {
            return null;
        }
        return "00-" + traceId.toLowerCase() + "-" + spanId.toLowerCase() + "-01";
    }

    /**
     * 获取当前线程 MDC 中的 traceId（为空返回 null）。
     */
    public static String currentTraceId() {
        return MDC.get(TraceConstants.MDC_TRACE_ID);
    }

    /**
     * 获取当前线程 MDC 中的 spanId（为空返回 null）。
     */
    public static String currentSpanId() {
        return MDC.get(TraceConstants.MDC_SPAN_ID);
    }

    /**
     * 获取当前线程 MDC 中的 requestId（为空返回 null）。
     */
    public static String currentRequestId() {
        return MDC.get(TraceConstants.MDC_REQUEST_ID);
    }

    /**
     * 获取当前线程 MDC 中的 traceId（Optional 形式，自动忽略空白值）。
     */
    public static Optional<String> currentTraceIdOpt() {
        return nonBlankOptional(currentTraceId());
    }

    /**
     * 获取当前线程 MDC 中的 spanId（Optional 形式，自动忽略空白值）。
     */
    public static Optional<String> currentSpanIdOpt() {
        return nonBlankOptional(currentSpanId());
    }

    /**
     * 获取当前线程 MDC 中的 requestId（Optional 形式，自动忽略空白值）。
     */
    public static Optional<String> currentRequestIdOpt() {
        return nonBlankOptional(currentRequestId());
    }

    private static Optional<String> nonBlankOptional(String value) {
        if (value == null || value.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(value.trim());
    }
}
