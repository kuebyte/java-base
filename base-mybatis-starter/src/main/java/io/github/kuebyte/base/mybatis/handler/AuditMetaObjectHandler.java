package io.github.kuebyte.base.mybatis.handler;

import com.baomidou.mybatisplus.core.handlers.MetaObjectHandler;
import org.apache.ibatis.reflection.MetaObject;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;

/**
 * 统一审计时间字段自动填充处理器：
 * <ul>
 *     <li>兼容多时间列形态：同时支持 {@link Long}/{@code long}（Unix 秒）、
 *     {@link Instant}、{@link OffsetDateTime} 与 {@link LocalDateTime}；</li>
 *     <li>插入时为 {@code createdAt}、{@code updatedAt} 自动补值（仅当原值为空或基本类型 0 时填充，不覆盖显式赋值）；</li>
 *     <li>更新时为 {@code updatedAt} 自动补值，统一使用单次时钟采样确保同一写入时间一致。</li>
 * </ul>
 */
public class AuditMetaObjectHandler implements MetaObjectHandler {

    /**
     * 创建时间属性名
     */
    public static final String FIELD_CREATED_AT = "createdAt";

    /**
     * 更新时间属性名
     */
    public static final String FIELD_UPDATED_AT = "updatedAt";

    private final Clock clock;

    public AuditMetaObjectHandler() {
        this(Clock.systemDefaultZone());
    }

    public AuditMetaObjectHandler(Clock clock) {
        this.clock = clock != null ? clock : Clock.systemDefaultZone();
    }

    @Override
    public void insertFill(MetaObject metaObject) {
        Instant now = clock.instant();
        fillInsertField(metaObject, FIELD_CREATED_AT, now);
        fillInsertField(metaObject, FIELD_UPDATED_AT, now);
    }

    @Override
    public void updateFill(MetaObject metaObject) {
        Instant now = clock.instant();
        fillUpdateField(metaObject, FIELD_UPDATED_AT, now);
    }

    private void fillInsertField(MetaObject metaObject, String fieldName, Instant now) {
        if (metaObject == null || !metaObject.hasSetter(fieldName)) {
            return;
        }
        Class<?> fieldType = metaObject.getSetterType(fieldName);
        if (fieldType == Long.class) {
            strictInsertFill(metaObject, fieldName, Long.class, now.getEpochSecond());
        } else if (fieldType == long.class) {
            Object current = getFieldValByName(fieldName, metaObject);
            if (!(current instanceof Long val) || val == 0L) {
                setFieldValByName(fieldName, now.getEpochSecond(), metaObject);
            }
        } else if (fieldType == Instant.class) {
            strictInsertFill(metaObject, fieldName, Instant.class, now);
        } else if (fieldType == OffsetDateTime.class) {
            strictInsertFill(metaObject, fieldName, OffsetDateTime.class, OffsetDateTime.ofInstant(now, clock.getZone()));
        } else if (fieldType == LocalDateTime.class) {
            strictInsertFill(metaObject, fieldName, LocalDateTime.class, LocalDateTime.ofInstant(now, clock.getZone()));
        }
    }

    private void fillUpdateField(MetaObject metaObject, String fieldName, Instant now) {
        if (metaObject == null || !metaObject.hasSetter(fieldName)) {
            return;
        }
        Class<?> fieldType = metaObject.getSetterType(fieldName);
        if (fieldType == Long.class) {
            strictUpdateFill(metaObject, fieldName, Long.class, now.getEpochSecond());
        } else if (fieldType == long.class) {
            Object current = getFieldValByName(fieldName, metaObject);
            if (!(current instanceof Long val) || val == 0L) {
                setFieldValByName(fieldName, now.getEpochSecond(), metaObject);
            }
        } else if (fieldType == Instant.class) {
            strictUpdateFill(metaObject, fieldName, Instant.class, now);
        } else if (fieldType == OffsetDateTime.class) {
            strictUpdateFill(metaObject, fieldName, OffsetDateTime.class, OffsetDateTime.ofInstant(now, clock.getZone()));
        } else if (fieldType == LocalDateTime.class) {
            strictUpdateFill(metaObject, fieldName, LocalDateTime.class, LocalDateTime.ofInstant(now, clock.getZone()));
        }
    }
}
