package io.github.kuebyte.base.mybatis.typehandler;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.List;

/**
 * PostgreSQL {@code jsonb} {@code List<Long>} 类型处理器（不声明类级 {@code @MappedTypes(List.class)}，
 * 避免与其他集合处理器冲突；反序列化同时兼容整型数组与数字字符串数组）。
 * <p>
 * 使用方式：在实体字段显式声明 {@code @TableField(typeHandler = LongListJsonbTypeHandler.class)}。
 */
public class LongListJsonbTypeHandler extends GenericJsonbTypeHandler<List<Long>> {

    private static final TypeReference<List<Long>> TYPE_REF = new TypeReference<>() {
    };

    public LongListJsonbTypeHandler() {
        super(TYPE_REF);
    }

    public LongListJsonbTypeHandler(ObjectMapper objectMapper) {
        super(TYPE_REF, objectMapper);
    }
}
