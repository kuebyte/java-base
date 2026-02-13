package io.github.kuebyte.base.mybatis.typehandler;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.List;

/**
 * PostgreSQL {@code jsonb} {@code List<String>} 类型处理器（不声明类级 {@code @MappedTypes(List.class)}，
 * 避免与 {@link LongListJsonbTypeHandler}、{@link SmallIntArrayTypeHandler} 在全局注册表发生覆盖冲突）。
 * <p>
 * 使用方式：在实体字段显式声明 {@code @TableField(typeHandler = StringListJsonbTypeHandler.class)}。
 */
public class StringListJsonbTypeHandler extends GenericJsonbTypeHandler<List<String>> {

    private static final TypeReference<List<String>> TYPE_REF = new TypeReference<>() {
    };

    public StringListJsonbTypeHandler() {
        super(TYPE_REF);
    }

    public StringListJsonbTypeHandler(ObjectMapper objectMapper) {
        super(TYPE_REF, objectMapper);
    }
}
