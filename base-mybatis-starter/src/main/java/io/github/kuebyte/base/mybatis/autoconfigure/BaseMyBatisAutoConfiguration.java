package io.github.kuebyte.base.mybatis.autoconfigure;

import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.core.handlers.MetaObjectHandler;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.OptimisticLockerInnerInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.kuebyte.base.mybatis.config.BaseMyBatisProperties;
import io.github.kuebyte.base.mybatis.handler.AuditMetaObjectHandler;
import io.github.kuebyte.base.mybatis.typehandler.GenericJsonbTypeHandler;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

import java.time.Clock;

/**
 * {@code base-mybatis-starter} 自动装配配置：
 * <ul>
 *     <li>自动注册 {@link MybatisPlusInterceptor}（内置 PostgreSQL 分页拦截器与乐观锁拦截器）；</li>
 *     <li>自动注册 {@link AuditMetaObjectHandler}，统一支持 Unix 秒 {@code Long} 与 {@code Instant}/{@code OffsetDateTime}/{@code LocalDateTime}；</li>
 *     <li>在容器初始化完毕后将 Spring 托管的 {@link ObjectMapper} 绑定至 {@link GenericJsonbTypeHandler}。</li>
 * </ul>
 */
@AutoConfiguration
@ConditionalOnClass({MybatisPlusInterceptor.class, MetaObjectHandler.class})
@EnableConfigurationProperties(BaseMyBatisProperties.class)
public class BaseMyBatisAutoConfiguration {

    /**
     * 注册统一 MyBatis-Plus 拦截器链：PostgreSQL 分页插件（含 maxLimit 防护）与可选乐观锁插件。
     */
    @Bean
    @ConditionalOnMissingBean(MybatisPlusInterceptor.class)
    public MybatisPlusInterceptor mybatisPlusInterceptor(BaseMyBatisProperties properties) {
        MybatisPlusInterceptor interceptor = new MybatisPlusInterceptor();

        PaginationInnerInterceptor pagination = new PaginationInnerInterceptor(DbType.POSTGRE_SQL);
        pagination.setMaxLimit(properties.getPaginationMaxLimit());
        pagination.setOverflow(properties.isPaginationOverflow());
        interceptor.addInnerInterceptor(pagination);

        if (properties.isEnableOptimisticLocker()) {
            interceptor.addInnerInterceptor(new OptimisticLockerInnerInterceptor());
        }
        return interceptor;
    }

    /**
     * 注册统一审计时间字段自动填充处理器（优先复用容器中的 {@link Clock} Bean）。
     */
    @Bean
    @ConditionalOnMissingBean(MetaObjectHandler.class)
    @ConditionalOnProperty(
            prefix = "base.mybatis",
            name = "enable-audit-fill",
            havingValue = "true",
            matchIfMissing = true
    )
    public MetaObjectHandler auditMetaObjectHandler(ObjectProvider<Clock> clockProvider) {
        return new AuditMetaObjectHandler(clockProvider.getIfAvailable(Clock::systemDefaultZone));
    }

    /**
     * 将 Spring 容器托管的 {@link ObjectMapper} 注入到 JSONB TypeHandler，确保与容器时区和模块配置一致。
     */
    @Bean
    @ConditionalOnClass(ObjectMapper.class)
    public SmartInitializingSingleton baseJsonbObjectMapperInitializer(
            ObjectProvider<ObjectMapper> objectMapperProvider
    ) {
        return () -> {
            ObjectMapper mapper = objectMapperProvider.getIfAvailable();
            if (mapper != null) {
                GenericJsonbTypeHandler.setGlobalObjectMapper(mapper);
            }
        };
    }
}
