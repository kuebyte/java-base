package io.github.kuebyte.base.core.json;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;

import java.io.IOException;

/**
 * 将 64 位整数 ID（Long/long）序列化为 JSON 字符串，内部委派给 Jackson 原生 {@link ToStringSerializer#instance}，
 * 避免前端 JS Number 精度丢失。
 */
public class StringIdSerializer extends JsonSerializer<Long> {

    @Override
    public void serialize(Long value, JsonGenerator gen, SerializerProvider serializers) throws IOException {
        if (value == null) {
            gen.writeNull();
            return;
        }
        ToStringSerializer.instance.serialize(value, gen, serializers);
    }
}
