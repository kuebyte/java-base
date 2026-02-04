package io.github.kuebyte.base.core.trace;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.springframework.beans.factory.ObjectProvider;

/**
 * Micrometer Tracing 桥接实现：安全读取容器内 {@link Tracer} 当前活动 Span 的 {@code traceId}/{@code spanId}。
 * <p>
 * 仅在类路径存在 {@code io.micrometer.tracing.Tracer} 时由自动装配注册，确保无 Tracing 依赖的服务不触发类加载异常。
 */
public class MicrometerTraceSpanSupplier implements TraceSpanSupplier {

    private final ObjectProvider<Tracer> tracerProvider;
    private final Tracer directTracer;

    public MicrometerTraceSpanSupplier(ObjectProvider<Tracer> tracerProvider) {
        this.tracerProvider = tracerProvider;
        this.directTracer = null;
    }

    public MicrometerTraceSpanSupplier(Tracer tracer) {
        this.tracerProvider = null;
        this.directTracer = tracer;
    }

    @Override
    public TraceContext.TraceSpan currentSpan() {
        Tracer tracer = directTracer != null
                ? directTracer
                : (tracerProvider != null ? tracerProvider.getIfAvailable() : null);
        if (tracer == null) {
            return null;
        }
        Span currentSpan = tracer.currentSpan();
        if (currentSpan == null || currentSpan.context() == null) {
            return null;
        }
        String traceId = currentSpan.context().traceId();
        String spanId = currentSpan.context().spanId();
        if (!TraceContext.isValidTraceId(traceId)) {
            return null;
        }
        String validSpanId = TraceContext.isValidSpanId(spanId) ? spanId.trim() : null;
        return new TraceContext.TraceSpan(traceId.trim(), validSpanId);
    }
}
