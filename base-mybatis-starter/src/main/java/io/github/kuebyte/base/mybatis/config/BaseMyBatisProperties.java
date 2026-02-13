package io.github.kuebyte.base.mybatis.config;

import jakarta.validation.constraints.Min;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * MyBatis-Plus 公共持久层底座配置属性（绑定前缀 {@code base.mybatis}）。
 */
@Data
@Validated
@ConfigurationProperties(prefix = "base.mybatis")
public class BaseMyBatisProperties {

    /**
     * PostgreSQL 分页单页最大条数上限，防止恶意超大分页拖垮数据库（默认 1000）
     */
    @Min(1)
    private long paginationMaxLimit = 1000L;

    /**
     * 请求页码超出总页数时是否回退到首页（默认 false，保持正常空页行为）
     */
    private boolean paginationOverflow = false;

    /**
     * 是否启用 MyBatis-Plus 乐观锁拦截器（配合实体 {@code @Version} 生效）
     */
    private boolean enableOptimisticLocker = true;

    /**
     * 是否自动注册审计时间字段填充器 {@code AuditMetaObjectHandler}
     */
    private boolean enableAuditFill = true;
}
