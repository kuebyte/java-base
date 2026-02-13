package io.github.kuebyte.base.mybatis.handler;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import lombok.Data;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.reflection.MetaObject;
import org.apache.ibatis.reflection.SystemMetaObject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link AuditMetaObjectHandler} 单元测试：覆盖 Unix 秒 Long/long 与 Instant/OffsetDateTime/LocalDateTime 自动填充。
 */
class AuditMetaObjectHandlerTest {

    private static final Instant FIXED_INSTANT = Instant.parse("2026-06-15T10:30:45Z");
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_INSTANT, SHANGHAI);

    @BeforeAll
    static void initTableMetadata() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "test");
        TableInfoHelper.initTableInfo(assistant, EpochSecondEntity.class);
        TableInfoHelper.initTableInfo(assistant, InstantEntity.class);
        TableInfoHelper.initTableInfo(assistant, OffsetDateTimeEntity.class);
        TableInfoHelper.initTableInfo(assistant, LocalDateTimeEntity.class);
    }

    @Test
    void shouldFillEpochSecondLongFieldsWithoutOverwritingExplicitValues() {
        AuditMetaObjectHandler handler = new AuditMetaObjectHandler(FIXED_CLOCK);

        EpochSecondEntity entity = new EpochSecondEntity();
        MetaObject meta = SystemMetaObject.forObject(entity);
        handler.insertFill(meta);

        assertThat(entity.getCreatedAt()).isEqualTo(FIXED_INSTANT.getEpochSecond());
        assertThat(entity.getUpdatedAt()).isEqualTo(FIXED_INSTANT.getEpochSecond());

        // 显式指定 createdAt 时不得被插入填充覆盖
        EpochSecondEntity explicit = new EpochSecondEntity();
        explicit.setCreatedAt(1700000000L);
        handler.insertFill(SystemMetaObject.forObject(explicit));
        assertThat(explicit.getCreatedAt()).isEqualTo(1700000000L);
        assertThat(explicit.getUpdatedAt()).isEqualTo(FIXED_INSTANT.getEpochSecond());

        // 更新时自动填充空的 updatedAt
        EpochSecondEntity updating = new EpochSecondEntity();
        updating.setCreatedAt(1700000000L);
        handler.updateFill(SystemMetaObject.forObject(updating));
        assertThat(updating.getCreatedAt()).isEqualTo(1700000000L);
        assertThat(updating.getUpdatedAt()).isEqualTo(FIXED_INSTANT.getEpochSecond());
    }

    @Test
    void shouldFillInstantOffsetDateTimeAndLocalDateTimeFields() {
        AuditMetaObjectHandler handler = new AuditMetaObjectHandler(FIXED_CLOCK);

        InstantEntity instantEntity = new InstantEntity();
        handler.insertFill(SystemMetaObject.forObject(instantEntity));
        assertThat(instantEntity.getCreatedAt()).isEqualTo(FIXED_INSTANT);
        assertThat(instantEntity.getUpdatedAt()).isEqualTo(FIXED_INSTANT);

        OffsetDateTimeEntity offsetEntity = new OffsetDateTimeEntity();
        handler.insertFill(SystemMetaObject.forObject(offsetEntity));
        OffsetDateTime expectedOffset = OffsetDateTime.ofInstant(FIXED_INSTANT, SHANGHAI);
        assertThat(offsetEntity.getCreatedAt()).isEqualTo(expectedOffset);
        assertThat(offsetEntity.getUpdatedAt()).isEqualTo(expectedOffset);

        LocalDateTimeEntity localEntity = new LocalDateTimeEntity();
        handler.insertFill(SystemMetaObject.forObject(localEntity));
        LocalDateTime expectedLocal = LocalDateTime.ofInstant(FIXED_INSTANT, SHANGHAI);
        assertThat(localEntity.getCreatedAt()).isEqualTo(expectedLocal);
        assertThat(localEntity.getUpdatedAt()).isEqualTo(expectedLocal);

        localEntity.setUpdatedAt(null);
        handler.updateFill(SystemMetaObject.forObject(localEntity));
        assertThat(localEntity.getUpdatedAt()).isEqualTo(expectedLocal);
    }

    @Data
    @TableName("test_epoch_second")
    static class EpochSecondEntity {
        @TableField(fill = FieldFill.INSERT)
        private Long createdAt;
        @TableField(fill = FieldFill.INSERT_UPDATE)
        private Long updatedAt;
    }

    @Data
    @TableName("test_instant")
    static class InstantEntity {
        @TableField(fill = FieldFill.INSERT)
        private Instant createdAt;
        @TableField(fill = FieldFill.INSERT_UPDATE)
        private Instant updatedAt;
    }

    @Data
    @TableName("test_offset_date_time")
    static class OffsetDateTimeEntity {
        @TableField(fill = FieldFill.INSERT)
        private OffsetDateTime createdAt;
        @TableField(fill = FieldFill.INSERT_UPDATE)
        private OffsetDateTime updatedAt;
    }

    @Data
    @TableName("test_local_date_time")
    static class LocalDateTimeEntity {
        @TableField(fill = FieldFill.INSERT)
        private LocalDateTime createdAt;
        @TableField(fill = FieldFill.INSERT_UPDATE)
        private LocalDateTime updatedAt;
    }
}
