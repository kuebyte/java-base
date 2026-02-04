package io.github.kuebyte.base.core.trace;

/**
 * 链路追踪 HTTP 请求头与 MDC 键常量定义。
 */
public final class TraceConstants {

    /**
     * W3C Trace Context 标准请求头
     */
    public static final String HEADER_TRACEPARENT = "traceparent";

    /**
     * 主链路追踪 ID 请求头
     */
    public static final String HEADER_X_TRACE_ID = "X-Trace-Id";

    /**
     * 兼容请求标识头
     */
    public static final String HEADER_X_REQUEST_ID = "X-Request-Id";

    /**
     * 兼容蛇形链路追踪请求头
     */
    public static final String HEADER_TRACE_ID = "trace_id";

    /**
     * Span ID 透传请求头
     */
    public static final String HEADER_X_SPAN_ID = "X-Span-Id";

    /**
     * SLF4J MDC 中的 traceId 键名
     */
    public static final String MDC_TRACE_ID = "traceId";

    /**
     * SLF4J MDC 中的 spanId 键名
     */
    public static final String MDC_SPAN_ID = "spanId";

    /**
     * SLF4J MDC 中的 requestId 键名
     */
    public static final String MDC_REQUEST_ID = "requestId";

    private TraceConstants() {
    }
}
