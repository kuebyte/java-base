package io.github.kuebyte.base.id;

import java.time.Instant;

/**
 * {@code id_segments} 号段记录实体。
 */
public record IdSegment(
        String bizTag,
        long maxId,
        long step,
        String description,
        Instant createdAt,
        Instant updatedAt
) {
}
