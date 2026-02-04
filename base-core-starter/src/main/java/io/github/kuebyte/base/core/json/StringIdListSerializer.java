package io.github.kuebyte.base.core.json;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;

import java.io.IOException;
import java.util.Collection;

/**
 * 将 64 位整数 ID 集合（{@code List<Long>} / {@code Set<Long>} / {@code Collection<Long>}）
 * 序列化为 JSON 字符串数组，防止前端大整数精度丢失。
 */
public class StringIdListSerializer extends JsonSerializer<Collection<Long>> {

    @Override
    public void serialize(Collection<Long> values, JsonGenerator gen, SerializerProvider serializers)
            throws IOException {
        if (values == null) {
            gen.writeNull();
            return;
        }
        gen.writeStartArray();
        for (Long value : values) {
            if (value == null) {
                gen.writeNull();
            } else {
                ToStringSerializer.instance.serialize(value, gen, serializers);
            }
        }
        gen.writeEndArray();
    }
}
