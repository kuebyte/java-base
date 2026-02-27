package io.github.kuebyte.base.id;

import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Locale;

/**
 * 基于 Spring JdbcTemplate 的多方言 {@code id_segments} 原子号段存储实现。
 * <p>
 * 关键设计：
 * <ul>
 *     <li>经典极简号段表结构（{@code biz_tag / max_id / step / description / created_at / updated_at}），不在数据库存放加密密钥；</li>
 *     <li>PostgreSQL 方言使用单条 {@code UPDATE ... RETURNING} 原子推进；MySQL / H2 等标准方言在独立事务内使用
 *         {@code SELECT ... FOR UPDATE} + {@code UPDATE} 保障多副本原子性；</li>
 *     <li>支持调用方传入动态步长 {@code requestedStep} 覆盖单次号段推进增量，不同节点可安全使用异构动态步长零重叠；</li>
 *     <li>号段推进强制在 {@link TransactionDefinition#PROPAGATION_REQUIRES_NEW} 独立事务中提交，避免外层业务事务回滚导致重号。</li>
 * </ul>
 */
@Slf4j
public class JdbcSegmentStore implements SegmentStore {

    public static final String DEFAULT_TABLE_NAME = "id_segments";
    public static final long DEFAULT_STEP = 1000L;

    /**
     * 数据库方言模式。
     */
    public enum Dialect {
        /** 自动按 JDBC DatabaseMetaData 识别 PostgreSQL 或标准 SQL */
        AUTO,
        /** PostgreSQL 单条 UPDATE ... RETURNING 与 ON CONFLICT 快路径 */
        POSTGRESQL,
        /** 标准 JDBC 悲观行锁（兼容 MySQL / MariaDB / H2 等） */
        STANDARD
    }

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate requiresNewTransactionTemplate;
    private final String tableName;
    private final boolean autoInit;
    private final long defaultStep;
    private final Dialect resolvedDialect;

    private final String pgUpdateByRequestedStepSql;
    private final String pgUpdateByTableStepSql;
    private final String pgInsertOnConflictSql;
    private final String selectSegmentSql;
    private final String selectForUpdateSql;
    private final String stdUpdateMaxIdSql;
    private final String stdInsertSql;
    private final String selectStepSql;

    private static final RowMapper<IdSegment> SEGMENT_ROW_MAPPER = (rs, rowNum) -> {
        Timestamp createdTs = rs.getTimestamp("created_at");
        Timestamp updatedTs = rs.getTimestamp("updated_at");
        String desc = rs.getString("description");
        return new IdSegment(
                rs.getString("biz_tag"),
                rs.getLong("max_id"),
                rs.getLong("step"),
                desc != null ? desc : "",
                createdTs != null ? createdTs.toInstant() : Instant.now(),
                updatedTs != null ? updatedTs.toInstant() : Instant.now()
        );
    };

    public JdbcSegmentStore(JdbcTemplate jdbcTemplate) {
        this(jdbcTemplate, null, DEFAULT_TABLE_NAME, true, DEFAULT_STEP, Dialect.AUTO);
    }

    public JdbcSegmentStore(JdbcTemplate jdbcTemplate, String tableName, boolean autoInit, long defaultStep) {
        this(jdbcTemplate, null, tableName, autoInit, defaultStep, Dialect.AUTO);
    }

    public JdbcSegmentStore(
            JdbcTemplate jdbcTemplate,
            PlatformTransactionManager transactionManager,
            String tableName,
            boolean autoInit,
            long defaultStep
    ) {
        this(jdbcTemplate, transactionManager, tableName, autoInit, defaultStep, Dialect.AUTO);
    }

    public JdbcSegmentStore(
            JdbcTemplate jdbcTemplate,
            PlatformTransactionManager transactionManager,
            String tableName,
            boolean autoInit,
            long defaultStep,
            Dialect dialect
    ) {
        if (jdbcTemplate == null) {
            throw new IllegalArgumentException("jdbcTemplate 不能为空");
        }
        String resolvedTable = (tableName == null || tableName.isBlank()) ? DEFAULT_TABLE_NAME : tableName.trim();
        validateTableName(resolvedTable);

        this.jdbcTemplate = jdbcTemplate;
        this.requiresNewTransactionTemplate = buildRequiresNewTransactionTemplate(jdbcTemplate, transactionManager);
        this.tableName = resolvedTable;
        this.autoInit = autoInit;
        this.defaultStep = defaultStep > 1L ? defaultStep : DEFAULT_STEP;
        this.resolvedDialect = detectDialect(jdbcTemplate, dialect);

        this.pgUpdateByRequestedStepSql = "UPDATE " + resolvedTable +
                " SET max_id = max_id + ?, updated_at = NOW()" +
                " WHERE biz_tag = ? AND step > 1" +
                " RETURNING biz_tag, max_id, CAST(? AS BIGINT) AS step," +
                " COALESCE(description, '') AS description, created_at, updated_at";

        this.pgUpdateByTableStepSql = "UPDATE " + resolvedTable +
                " SET max_id = max_id + step, updated_at = NOW()" +
                " WHERE biz_tag = ? AND step > 1" +
                " RETURNING biz_tag, max_id, step," +
                " COALESCE(description, '') AS description, created_at, updated_at";

        this.pgInsertOnConflictSql = "INSERT INTO " + resolvedTable +
                " (biz_tag, max_id, step, description, created_at, updated_at)" +
                " VALUES (?, 0, ?, ?, NOW(), NOW())" +
                " ON CONFLICT (biz_tag) DO NOTHING";

        this.selectSegmentSql = "SELECT biz_tag, max_id, step," +
                " COALESCE(description, '') AS description, created_at, updated_at" +
                " FROM " + resolvedTable + " WHERE biz_tag = ?";

        this.selectForUpdateSql = this.selectSegmentSql + " FOR UPDATE";

        this.stdUpdateMaxIdSql = "UPDATE " + resolvedTable +
                " SET max_id = ?, updated_at = CURRENT_TIMESTAMP WHERE biz_tag = ?";

        this.stdInsertSql = "INSERT INTO " + resolvedTable +
                " (biz_tag, max_id, step, description, created_at, updated_at)" +
                " VALUES (?, 0, ?, ?, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)";

        this.selectStepSql = "SELECT step FROM " + resolvedTable + " WHERE biz_tag = ?";
    }

    public String getTableName() {
        return tableName;
    }

    public Dialect getResolvedDialect() {
        return resolvedDialect;
    }

    TransactionTemplate getRequiresNewTransactionTemplate() {
        return requiresNewTransactionTemplate;
    }

    @Override
    public IdSegment allocateSegment(String bizTag, long requestedStep, String description) {
        String normalizedTag = normalizeBizTag(bizTag);
        if (requiresNewTransactionTemplate == null) {
            return doAllocateSegment(normalizedTag, requestedStep, description);
        }
        // 号段推进必须在独立新事务中提交，确保外层业务事务回滚时不会回退 max_id 造成重号
        IdSegment allocated = requiresNewTransactionTemplate.execute(
                status -> doAllocateSegment(normalizedTag, requestedStep, description));
        if (allocated == null) {
            throw new IllegalStateException("分配号段返回为空 (biz_tag=" + normalizedTag + ")");
        }
        return allocated;
    }

    private IdSegment doAllocateSegment(String normalizedTag, long requestedStep, String description) {
        if (resolvedDialect == Dialect.POSTGRESQL) {
            return allocatePostgres(normalizedTag, requestedStep, description);
        }
        return allocateStandard(normalizedTag, requestedStep, description);
    }

    private IdSegment allocatePostgres(String normalizedTag, long requestedStep, String description) {
        IdSegment seg = pgAtomicAdvance(normalizedTag, requestedStep);
        if (seg == null) {
            if (!autoInit) {
                throw classifyMissingOrInvalid(normalizedTag);
            }
            checkInvalidExistingStep(normalizedTag);

            long initStep = resolveInitStep(requestedStep);
            String desc = description != null ? description : "";
            jdbcTemplate.update(pgInsertOnConflictSql, normalizedTag, initStep, desc);

            seg = pgAtomicAdvance(normalizedTag, requestedStep);
            if (seg == null) {
                throw classifyMissingOrInvalid(normalizedTag);
            }
        }
        if (seg.step() <= 1L) {
            throw new IllegalStateException("号段步长 step 必须大于 1 (biz_tag=" + normalizedTag + ", step=" + seg.step() + ")");
        }
        return seg;
    }

    private IdSegment pgAtomicAdvance(String bizTag, long requestedStep) {
        List<IdSegment> rows;
        if (requestedStep > 1L) {
            rows = jdbcTemplate.query(
                    pgUpdateByRequestedStepSql,
                    SEGMENT_ROW_MAPPER,
                    requestedStep,
                    bizTag,
                    requestedStep
            );
        } else {
            rows = jdbcTemplate.query(pgUpdateByTableStepSql, SEGMENT_ROW_MAPPER, bizTag);
        }
        return rows.isEmpty() ? null : rows.get(0);
    }

    private IdSegment allocateStandard(String normalizedTag, long requestedStep, String description) {
        List<IdSegment> rows = jdbcTemplate.query(selectForUpdateSql, SEGMENT_ROW_MAPPER, normalizedTag);
        if (rows.isEmpty()) {
            if (!autoInit) {
                throw new IllegalStateException("未找到对应的 biz_tag 号段记录 (biz_tag=" + normalizedTag + ")");
            }
            long initStep = resolveInitStep(requestedStep);
            String desc = description != null ? description : "";
            try {
                jdbcTemplate.update(stdInsertSql, normalizedTag, initStep, desc);
            } catch (DuplicateKeyException ignored) {
                // 并发节点抢先初始化同一 biz_tag，重新加行锁读取即可
            }
            rows = jdbcTemplate.query(selectForUpdateSql, SEGMENT_ROW_MAPPER, normalizedTag);
            if (rows.isEmpty()) {
                throw new IllegalStateException("未找到对应的 biz_tag 号段记录 (biz_tag=" + normalizedTag + ")");
            }
        }

        IdSegment current = rows.get(0);
        if (current.step() <= 1L) {
            throw new IllegalStateException(
                    "号段步长 step 必须大于 1 (biz_tag=" + normalizedTag + ", step=" + current.step() + ")");
        }

        long effectiveStep = requestedStep > 1L ? requestedStep : current.step();
        long newMaxId = Math.addExact(current.maxId(), effectiveStep);
        jdbcTemplate.update(stdUpdateMaxIdSql, newMaxId, normalizedTag);

        return new IdSegment(
                current.bizTag(),
                newMaxId,
                effectiveStep,
                current.description(),
                current.createdAt(),
                Instant.now()
        );
    }

    @Override
    public IdSegment getSegment(String bizTag) {
        String normalizedTag = normalizeBizTag(bizTag);
        List<IdSegment> rows = jdbcTemplate.query(selectSegmentSql, SEGMENT_ROW_MAPPER, normalizedTag);
        if (rows.isEmpty()) {
            throw new IllegalStateException("未找到对应的 biz_tag 号段记录 (biz_tag=" + normalizedTag + ")");
        }
        return rows.get(0);
    }

    private static Dialect detectDialect(JdbcTemplate jdbcTemplate, Dialect configured) {
        if (configured != null && configured != Dialect.AUTO) {
            return configured;
        }
        DataSource dataSource = jdbcTemplate.getDataSource();
        if (dataSource == null) {
            return Dialect.POSTGRESQL;
        }
        try (Connection conn = dataSource.getConnection()) {
            DatabaseMetaData meta = conn.getMetaData();
            String product = meta != null && meta.getDatabaseProductName() != null
                    ? meta.getDatabaseProductName().toLowerCase(Locale.ROOT)
                    : "";
            if (product.contains("postgresql")) {
                return Dialect.POSTGRESQL;
            }
            return Dialect.STANDARD;
        } catch (Exception ex) {
            log.warn("自动检测数据库方言失败，默认使用 POSTGRESQL 方言: {}", ex.getMessage());
            return Dialect.POSTGRESQL;
        }
    }

    private static TransactionTemplate buildRequiresNewTransactionTemplate(
            JdbcTemplate jdbcTemplate,
            PlatformTransactionManager transactionManager
    ) {
        PlatformTransactionManager resolved = transactionManager;
        if (resolved == null) {
            DataSource dataSource = jdbcTemplate.getDataSource();
            if (dataSource != null) {
                resolved = new DataSourceTransactionManager(dataSource);
            }
        }
        if (resolved == null) {
            log.warn("JdbcSegmentStore 未检测到 PlatformTransactionManager 或 DataSource，无法启用 REQUIRES_NEW 独立事务隔离");
            return null;
        }
        TransactionTemplate template = new TransactionTemplate(resolved);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        template.setName("id.allocateSegment");
        return template;
    }

    private void checkInvalidExistingStep(String bizTag) {
        List<Long> steps = jdbcTemplate.query(selectStepSql, (rs, rowNum) -> rs.getLong("step"), bizTag);
        if (!steps.isEmpty() && steps.get(0) <= 1L) {
            throw new IllegalStateException("号段步长 step 必须大于 1 (biz_tag=" + bizTag + ", step=" + steps.get(0) + ")");
        }
    }

    private IllegalStateException classifyMissingOrInvalid(String bizTag) {
        checkInvalidExistingStep(bizTag);
        return new IllegalStateException("未找到对应的 biz_tag 号段记录 (biz_tag=" + bizTag + ")");
    }

    private long resolveInitStep(long requested) {
        return requested > 1L ? requested : defaultStep;
    }

    private static String normalizeBizTag(String bizTag) {
        if (bizTag == null || bizTag.isBlank()) {
            throw new IllegalArgumentException("biz_tag 不能为空");
        }
        return bizTag.trim();
    }

    /**
     * 校验号段表名（仅允许安全标识符及单层 schema.table 形式），防止 SQL 注入。
     */
    static void validateTableName(String name) {
        if (name == null || name.isEmpty()) {
            throw new IllegalArgumentException("无效的号段表名");
        }
        int dotIdx = name.indexOf('.');
        if (dotIdx < 0) {
            if (!isSafeIdentifier(name)) {
                throw new IllegalArgumentException("无效的号段表名: " + name);
            }
            return;
        }
        String schema = name.substring(0, dotIdx);
        String table = name.substring(dotIdx + 1);
        if (!isSafeIdentifier(schema) || !isSafeIdentifier(table)) {
            throw new IllegalArgumentException("无效的号段表名: " + name);
        }
    }

    private static boolean isSafeIdentifier(String ident) {
        if (ident.isEmpty() || ident.length() > 128) {
            return false;
        }
        for (int i = 0; i < ident.length(); i++) {
            char ch = ident.charAt(i);
            boolean letter = (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') || ch == '_';
            boolean digit = (ch >= '0' && ch <= '9');
            if (i == 0 && !letter) {
                return false;
            }
            if (!letter && !digit) {
                return false;
            }
        }
        return true;
    }
}
