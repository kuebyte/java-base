package io.github.kuebyte.base.id;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

/**
 * Leaf-Segment 分布式发号器配置属性（绑定前缀：{@code base.id}）。
 */
@Data
@ConfigurationProperties(prefix = "base.id")
public class BaseIdProperties {

    /**
     * 是否启用分布式发号器（默认 false，需按服务显式开启）
     */
    private boolean enabled = false;

    /**
     * 号段持久化表名（默认 id_segments）
     */
    private String tableName = JdbcSegmentStore.DEFAULT_TABLE_NAME;

    /**
     * 数据库方言（AUTO 自动按 JDBC 元数据识别 PostgreSQL 或标准 SQL）
     */
    private JdbcSegmentStore.Dialect dialect = JdbcSegmentStore.Dialect.AUTO;

    /**
     * 自动初始化号段时的默认步长（必须 > 1）
     */
    private long defaultStep = JdbcSegmentStore.DEFAULT_STEP;

    /**
     * 双缓冲异步预取阈值（已消耗比例，默认 0.2 即消耗 20% 时触发预取）
     */
    private double preloadThreshold = LeafSegmentGenerator.DEFAULT_PRELOAD_THRESHOLD;

    /**
     * 号段耗尽时等待备用号段切换的最大毫秒数，超时自动降级至 Snowflake
     */
    private long switchWaitTimeoutMs = LeafSegmentGenerator.DEFAULT_SWITCH_WAIT_TIMEOUT_MS;

    /**
     * 降级模式下后台探测数据库恢复的轮询周期（毫秒）
     */
    private long recoverIntervalMs = LeafSegmentGenerator.DEFAULT_RECOVER_INTERVAL_MS;

    /**
     * 后台申请号段的最大重试次数
     */
    private int loadMaxRetries = LeafSegmentGenerator.DEFAULT_LOAD_MAX_RETRIES;

    /**
     * biz_tag 在表中不存在时是否自动幂等初始化记录（默认 true）
     */
    private boolean autoInit = true;

    /**
     * Feistel 双射混淆配置（开启时由主密钥按 bizTag 确定性派生轮密钥）
     */
    private ObfuscationProperties obfuscation = new ObfuscationProperties();

    /**
     * Snowflake 降级发号器配置
     */
    private SnowflakeProperties snowflake = new SnowflakeProperties();

    /**
     * 动态步长自适应配置
     */
    private DynamicStepProperties dynamicStep = new DynamicStepProperties();

    /**
     * 预注册的业务标签配置（应用启动阶段异步预热）
     */
    private List<BizTagConfig> bizTags = new ArrayList<>();

    /**
     * Feistel 双射混淆配置项。
     */
    @Data
    public static class ObfuscationProperties {

        /**
         * 是否启用 Feistel 双射混淆（默认 true，隐藏自增单量防枚举）
         */
        private boolean enabled = true;

        /**
         * 混淆主密钥（开启混淆时必须通过配置或环境变量提供）
         */
        private String secret = "";

        /**
         * Feistel 偶数位宽（默认 60 位，合法区间 [4, 60]；需兼容 JS Number 精度时可设为 50）
         */
        private int bits = FeistelCipher.DEFAULT_FEISTEL_BITS;
    }

    /**
     * Snowflake 本地降级发号配置项。
     */
    @Data
    public static class SnowflakeProperties {

        /**
         * 显式指定工作节点 ID（范围 [0, 1023]；未配置时优先读取环境变量 ID_WORKER_ID，缺省基于主机名与网卡地址派生）
         */
        private Integer workerId;

        /**
         * 降级 Snowflake 自定义纪元毫秒时间戳（默认 2026-01-01 00:00:00 UTC）
         */
        private long epochMillis = SnowflakeFallbackGenerator.DEFAULT_EPOCH;
    }

    /**
     * 动态步长扩缩容配置项（类似美团 Leaf 动态步长策略）。
     */
    @Data
    public static class DynamicStepProperties {

        /**
         * 是否启用动态步长自适应（默认 true）
         */
        private boolean enabled = true;

        /**
         * 动态步长下限（必须 > 1，默认 1000）
         */
        private long minStep = JdbcSegmentStore.DEFAULT_STEP;

        /**
         * 动态步长上限（默认 1,000,000）
         */
        private long maxStep = LeafSegmentGenerator.DEFAULT_MAX_DYNAMIC_STEP;

        /**
         * 扩容阈值（毫秒）：若单个号段消耗耗时低于该值，下次申请步长翻倍（默认 15 分钟）
         */
        private long expandThresholdMs = LeafSegmentGenerator.DEFAULT_EXPAND_THRESHOLD_MS;

        /**
         * 缩容阈值（毫秒）：若单个号段消耗耗时超过该值，下次申请步长减半（默认 30 分钟）
         */
        private long shrinkThresholdMs = LeafSegmentGenerator.DEFAULT_SHRINK_THRESHOLD_MS;
    }

    /**
     * 单个业务发号标签配置项。
     */
    @Data
    public static class BizTagConfig {
        private String bizTag;
        private long step = JdbcSegmentStore.DEFAULT_STEP;
        private long minStep = 0L;
        private long maxStep = 0L;
        private String description = "";
    }
}
