package io.github.kuebyte.base.mybatis.typehandler;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.apache.ibatis.type.BaseTypeHandler;
import org.apache.ibatis.type.JdbcType;
import org.postgresql.util.PGobject;

import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/**
 * PostgreSQL {@code jsonb} 通用 MyBatis 类型处理器（无类级 {@code @MappedTypes} 冲突）：
 * <ul>
 *     <li>通过实体字段 {@code @TableField(typeHandler = ...)} 或 XML {@code typeHandler} 显式绑定，杜绝全局集合类型冲突；</li>
 *     <li>Spring 容器启动后由 {@code BaseMyBatisAutoConfiguration} 绑定容器托管 {@link ObjectMapper}，
 *     脱离容器运行单测时自动回退至标准配置副本。</li>
 * </ul>
 *
 * @param <T> 映射的 Java 目标类型
 */
public class GenericJsonbTypeHandler<T> extends BaseTypeHandler<T> {

    private static volatile ObjectMapper globalObjectMapper;

    private final ObjectMapper customObjectMapper;
    private final Class<T> targetClass;
    private final TypeReference<T> typeReference;

    public GenericJsonbTypeHandler(Class<T> targetClass) {
        this(targetClass, null);
    }

    public GenericJsonbTypeHandler(Class<T> targetClass, ObjectMapper objectMapper) {
        if (targetClass == null) {
            throw new IllegalArgumentException("targetClass 不能为空");
        }
        this.targetClass = targetClass;
        this.typeReference = null;
        this.customObjectMapper = objectMapper;
    }

    protected GenericJsonbTypeHandler(TypeReference<T> typeReference) {
        this(typeReference, null);
    }

    protected GenericJsonbTypeHandler(TypeReference<T> typeReference, ObjectMapper objectMapper) {
        if (typeReference == null) {
            throw new IllegalArgumentException("typeReference 不能为空");
        }
        this.targetClass = null;
        this.typeReference = typeReference;
        this.customObjectMapper = objectMapper;
    }

    /**
     * 绑定 Spring 容器托管的全局 {@link ObjectMapper}（由自动装配在启动阶段调用）。
     */
    public static void setGlobalObjectMapper(ObjectMapper objectMapper) {
        globalObjectMapper = objectMapper;
    }

    /**
     * 获取当前生效的全局 {@link ObjectMapper}（未绑定容器实例时延迟创建标准配置副本）。
     */
    public static ObjectMapper getGlobalObjectMapper() {
        ObjectMapper current = globalObjectMapper;
        if (current != null) {
            return current;
        }
        synchronized (GenericJsonbTypeHandler.class) {
            if (globalObjectMapper == null) {
                globalObjectMapper = createFallbackObjectMapper();
            }
            return globalObjectMapper;
        }
    }

    @Override
    public void setNonNullParameter(PreparedStatement ps, int i, T parameter, JdbcType jdbcType)
            throws SQLException {
        String json = serialize(parameter);
        PGobject pgObject = new PGobject();
        pgObject.setType("jsonb");
        pgObject.setValue(json);
        ps.setObject(i, pgObject);
    }

    @Override
    public T getNullableResult(ResultSet rs, String columnName) throws SQLException {
        return parseObject(rs.getObject(columnName));
    }

    @Override
    public T getNullableResult(ResultSet rs, int columnIndex) throws SQLException {
        return parseObject(rs.getObject(columnIndex));
    }

    @Override
    public T getNullableResult(CallableStatement cs, int columnIndex) throws SQLException {
        return parseObject(cs.getObject(columnIndex));
    }

    protected ObjectMapper resolveObjectMapper() {
        return customObjectMapper != null ? customObjectMapper : getGlobalObjectMapper();
    }

    protected String serialize(T parameter) throws SQLException {
        try {
            return resolveObjectMapper().writeValueAsString(parameter);
        } catch (Exception ex) {
            throw new SQLException("序列化 PostgreSQL jsonb 字段失败: " + ex.getMessage(), ex);
        }
    }

    protected T parseObject(Object raw) throws SQLException {
        if (raw == null) {
            return null;
        }
        String json = (raw instanceof PGobject pgObject) ? pgObject.getValue() : raw.toString();
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            ObjectMapper mapper = resolveObjectMapper();
            if (typeReference != null) {
                return mapper.readValue(json, typeReference);
            }
            return mapper.readValue(json, targetClass);
        } catch (Exception ex) {
            throw new SQLException("反序列化 PostgreSQL jsonb 字段失败: " + ex.getMessage(), ex);
        }
    }

    private static ObjectMapper createFallbackObjectMapper() {
        ObjectMapper mapper = new ObjectMapper();
        mapper.registerModule(new JavaTimeModule());
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        mapper.disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        return mapper;
    }
}
