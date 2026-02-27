package io.github.kuebyte.base.id;

/**
 * 单个业务标签发号器的运行时观测统计快照。
 */
public record GeneratorStats(
        String bizTag,
        long currentId,
        long segmentMin,
        long segmentMax,
        long currentStep,
        boolean standbyReady,
        boolean degraded,
        long degradedCount,
        long lastDegradedAtMs,
        long totalAllocated,
        long totalIssued,
        long fallbackIssued,
        long preloadCount,
        long switchCount
) {
}
