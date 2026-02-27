package io.github.kuebyte.base.id.autoconfigure;

import io.github.kuebyte.base.id.BaseIdProperties;
import io.github.kuebyte.base.id.IdGenerator;
import io.github.kuebyte.base.id.JdbcSegmentStore;
import io.github.kuebyte.base.id.LeafIdGeneratorManager;
import io.github.kuebyte.base.id.SegmentStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.jdbc.DataSourceTransactionManagerAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.JdbcTemplateAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * 分布式发号器自动装配：当 {@code base.id.enabled=true} 且存在 {@link JdbcTemplate} 时生效。
 */
@AutoConfiguration(after = {JdbcTemplateAutoConfiguration.class, DataSourceTransactionManagerAutoConfiguration.class})
@EnableConfigurationProperties(BaseIdProperties.class)
@ConditionalOnProperty(prefix = "base.id", name = "enabled", havingValue = "true")
public class BaseIdAutoConfiguration {

    @Bean
    @ConditionalOnBean(JdbcTemplate.class)
    @ConditionalOnMissingBean(SegmentStore.class)
    public SegmentStore baseSegmentStore(
            JdbcTemplate jdbcTemplate,
            ObjectProvider<PlatformTransactionManager> transactionManagerProvider,
            BaseIdProperties properties
    ) {
        return new JdbcSegmentStore(
                jdbcTemplate,
                transactionManagerProvider.getIfAvailable(),
                properties.getTableName(),
                properties.isAutoInit(),
                properties.getDefaultStep(),
                properties.getDialect()
        );
    }

    @Bean
    @ConditionalOnBean(SegmentStore.class)
    @ConditionalOnMissingBean(IdGenerator.class)
    public LeafIdGeneratorManager baseIdGenerator(SegmentStore segmentStore, BaseIdProperties properties) {
        return new LeafIdGeneratorManager(segmentStore, properties);
    }
}
