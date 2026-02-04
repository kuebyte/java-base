package io.github.kuebyte.base.core.trace;

/**
 * 当前活动链路 Span 标识提供器，用于解耦 {@link TraceIdFilter} 与可选的 Micrometer Tracing 依赖。
 */
@FunctionalInterface
public interface TraceSpanSupplier {

    /**
     * 读取当前线程绑定的活动 Span（如 Micrometer Tracing 当前 Span）；若不存在有效活动 Span 返回 {@code null}。
     */
    TraceContext.TraceSpan currentSpan();
}
