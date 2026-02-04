package io.github.kuebyte.base.core.json;

import com.fasterxml.jackson.annotation.JacksonAnnotationsInside;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 64 位整数 ID 集合（{@code List<Long>} / {@code Set<Long>} / {@code Collection<Long>}）专用 Jackson 组合注解：
 * 序列化输出 JSON 字符串数组（如 ["9007199254740993"]），反序列化兼容字符串与数字混合数组并自动过滤空白元素。
 */
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.FIELD, ElementType.METHOD, ElementType.PARAMETER, ElementType.RECORD_COMPONENT})
@JacksonAnnotationsInside
@JsonSerialize(using = StringIdListSerializer.class)
@JsonDeserialize(using = StringIdListDeserializer.class)
public @interface JsonStringIdList {
}
