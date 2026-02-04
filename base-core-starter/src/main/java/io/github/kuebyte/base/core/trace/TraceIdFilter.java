package io.github.kuebyte.base.core.trace;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * HTTP 链路追踪过滤器：优先对接 Micrometer Tracing 当前活动 Span 的 {@code traceId}/{@code spanId}，
 * 无活动 Tracer 时平滑回退至 W3C {@code traceparent}、兼容请求头及 {@link TraceContext} 本地生成，
 * 并统一写入 SLF4J MDC 与回写 {@code X-Trace-Id}/{@code X-Request-Id} 响应头。
 */
public class TraceIdFilter extends OncePerRequestFilter {

    private final TraceSpanSupplier activeSpanSupplier;

    public TraceIdFilter() {
        this(null);
    }

    public TraceIdFilter(TraceSpanSupplier activeSpanSupplier) {
        this.activeSpanSupplier = activeSpanSupplier;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        String prevTraceId = MDC.get(TraceConstants.MDC_TRACE_ID);
        String prevSpanId = MDC.get(TraceConstants.MDC_SPAN_ID);
        String prevRequestId = MDC.get(TraceConstants.MDC_REQUEST_ID);

        try {
            TraceContext.TraceSpan activeSpan = resolveActiveSpan();
            TraceContext.TraceParent parsed = TraceContext.parseTraceparent(
                    request.getHeader(TraceConstants.HEADER_TRACEPARENT));

            String traceId = firstNonBlank(
                    activeSpan != null ? activeSpan.traceId() : null,
                    request.getHeader(TraceConstants.HEADER_X_TRACE_ID),
                    parsed != null ? parsed.traceId() : null,
                    request.getHeader(TraceConstants.HEADER_X_REQUEST_ID),
                    request.getHeader(TraceConstants.HEADER_TRACE_ID)
            );
            if (traceId == null) {
                traceId = TraceContext.generateTraceId();
            }

            String spanId = firstNonBlank(
                    activeSpan != null ? activeSpan.spanId() : null,
                    parsed != null ? parsed.spanId() : null,
                    request.getHeader(TraceConstants.HEADER_X_SPAN_ID)
            );
            if (spanId == null) {
                spanId = TraceContext.generateSpanId();
            }

            String requestId = firstNonBlank(
                    request.getHeader(TraceConstants.HEADER_X_REQUEST_ID),
                    traceId
            );

            MDC.put(TraceConstants.MDC_TRACE_ID, traceId);
            MDC.put(TraceConstants.MDC_SPAN_ID, spanId);
            MDC.put(TraceConstants.MDC_REQUEST_ID, requestId);

            // 将链路标识回写至响应头，保持客户端与网关排查定位完全兼容
            response.setHeader(TraceConstants.HEADER_X_TRACE_ID, traceId);
            response.setHeader(TraceConstants.HEADER_X_REQUEST_ID, requestId);

            filterChain.doFilter(request, response);
        } finally {
            restoreMdc(TraceConstants.MDC_TRACE_ID, prevTraceId);
            restoreMdc(TraceConstants.MDC_SPAN_ID, prevSpanId);
            restoreMdc(TraceConstants.MDC_REQUEST_ID, prevRequestId);
        }
    }

    private TraceContext.TraceSpan resolveActiveSpan() {
        if (activeSpanSupplier == null) {
            return null;
        }
        TraceContext.TraceSpan span = activeSpanSupplier.currentSpan();
        if (span == null || !TraceContext.isValidTraceId(span.traceId())) {
            return null;
        }
        String validSpanId = TraceContext.isValidSpanId(span.spanId()) ? span.spanId().trim() : null;
        return new TraceContext.TraceSpan(span.traceId().trim(), validSpanId);
    }

    private static void restoreMdc(String key, String previousValue) {
        if (previousValue == null) {
            MDC.remove(key);
        } else {
            MDC.put(key, previousValue);
        }
    }

    private static String firstNonBlank(String... candidates) {
        for (String candidate : candidates) {
            if (candidate != null && !candidate.isBlank()) {
                return candidate.trim();
            }
        }
        return null;
    }
}
