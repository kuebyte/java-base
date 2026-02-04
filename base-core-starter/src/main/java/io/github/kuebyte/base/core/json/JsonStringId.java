package io.github.kuebyte.base.core.json;

import com.fasterxml.jackson.annotation.JacksonAnnotationsInside;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 64 位整数 ID 专用 Jackson 组合注解：
 * <ul>
 *     <li>序列化时强制输出为 JSON String，防止 JavaScript 超过 2^53-1 时精度截断；</li>
 *     <li>反序列化时同时兼容 JSON String（如 "9007199254740993"）与 JSON Number。</li>
 * </ul>
 */
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.FIELD, ElementType.METHOD, ElementType.PARAMETER, ElementType.RECORD_COMPONENT})
@JacksonAnnotationsInside
@JsonSerialize(using = StringIdSerializer.class)
@JsonDeserialize(using = StringIdDeserializer.class)
public @interface JsonStringId {
}
