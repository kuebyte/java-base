package io.github.kuebyte.base.mybatis.autoconfigure;

import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.core.handlers.MetaObjectHandler;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.InnerInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.OptimisticLockerInnerInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.kuebyte.base.mybatis.handler.AuditMetaObjectHandler;
import io.github.kuebyte.base.mybatis.typehandler.GenericJsonbTypeHandler;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link BaseMyBatisAutoConfiguration} 自动装配单元测试。
 */
class BaseMyBatisAutoConfigurationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(BaseMyBatisAutoConfiguration.class));

    @Test
    void shouldAutoConfigurePgPaginationOptimisticLockerAuditFillAndObjectMapper() {
        ObjectMapper customMapper = new ObjectMapper();
        contextRunner
                .withBean(ObjectMapper.class, () -> customMapper)
                .withPropertyValues("base.mybatis.pagination-max-limit=500")
                .run(context -> {
                    assertThat(context).hasSingleBean(MybatisPlusInterceptor.class);
                    MybatisPlusInterceptor interceptor = context.getBean(MybatisPlusInterceptor.class);
                    List<InnerInterceptor> inners = interceptor.getInterceptors();
                    assertThat(inners).hasSize(2);
                    assertThat(inners.get(0)).isInstanceOf(PaginationInnerInterceptor.class);
                    PaginationInnerInterceptor pagination = (PaginationInnerInterceptor) inners.get(0);
                    assertThat(pagination.getDbType()).isEqualTo(DbType.POSTGRE_SQL);
                    assertThat(pagination.getMaxLimit()).isEqualTo(500L);
                    assertThat(inners.get(1)).isInstanceOf(OptimisticLockerInnerInterceptor.class);

                    assertThat(context).hasSingleBean(MetaObjectHandler.class);
                    assertThat(context.getBean(MetaObjectHandler.class)).isInstanceOf(AuditMetaObjectHandler.class);
                    assertThat(GenericJsonbTypeHandler.getGlobalObjectMapper()).isSameAs(customMapper);
                });
    }

    @Test
    void shouldRespectDisableSwitches() {
        contextRunner
                .withPropertyValues(
                        "base.mybatis.enable-optimistic-locker=false",
                        "base.mybatis.enable-audit-fill=false"
                )
                .run(context -> {
                    MybatisPlusInterceptor interceptor = context.getBean(MybatisPlusInterceptor.class);
                    assertThat(interceptor.getInterceptors()).hasSize(1);
                    assertThat(interceptor.getInterceptors().get(0)).isInstanceOf(PaginationInnerInterceptor.class);
                    assertThat(context).doesNotHaveBean(MetaObjectHandler.class);
                });
    }
}
