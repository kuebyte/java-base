package io.github.kuebyte.base.core.json;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

/**
 * 全局 Jackson 序列化/反序列化工具类，同时提供 camelCase 与 snake_case 两种命名策略实例。
 */
public final class JsonUtils {

    private static final ObjectMapper CAMEL_MAPPER = createObjectMapper(false);
    private static final ObjectMapper SNAKE_MAPPER = createObjectMapper(true);

    private JsonUtils() {
    }

    /**
     * 构造预配置的标准 ObjectMapper（开启 JavaTimeModule、关闭时间戳写日期、忽略未知字段）。
     *
     * @param snakeCase 是否启用 snake_case 属性命名策略
     */
    public static ObjectMapper createObjectMapper(boolean snakeCase) {
        ObjectMapper mapper = new ObjectMapper();
        mapper.registerModule(new JavaTimeModule());
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        mapper.disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        if (snakeCase) {
            mapper.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        }
        return mapper;
    }

    /**
     * 获取默认 camelCase 共享 ObjectMapper（只读使用，请勿在外部修改其配置）。
     *
     * @deprecated 静态 ObjectMapper 脱离 Spring 容器配置（如时区与自定义模块），业务层请优先直接注入容器托管的 {@link ObjectMapper}。
     */
    @Deprecated
    public static ObjectMapper defaultMapper() {
        return CAMEL_MAPPER;
    }

    /**
     * 获取 snake_case 共享 ObjectMapper（只读使用，请勿在外部修改其配置）。
     *
     * @deprecated 静态 ObjectMapper 脱离 Spring 容器配置，业务层请优先直接注入容器托管的 {@link ObjectMapper} 并配合 {@code @JsonProperty}。
     */
    @Deprecated
    public static ObjectMapper snakeCaseMapper() {
        return SNAKE_MAPPER;
    }

    /**
     * 使用默认 camelCase 策略将对象序列化为 JSON 字符串。
     */
    public static String toJson(Object value) {
        return writeJson(CAMEL_MAPPER, value);
    }

    /**
     * 使用 snake_case 策略将对象序列化为 JSON 字符串。
     */
    public static String toSnakeJson(Object value) {
        return writeJson(SNAKE_MAPPER, value);
    }

    /**
     * 使用默认 camelCase 策略反序列化 JSON 字符串。
     */
    public static <T> T fromJson(String json, Class<T> clazz) {
        return readJson(CAMEL_MAPPER, json, clazz);
    }

    /**
     * 使用默认 camelCase 策略反序列化泛型 JSON 字符串。
     */
    public static <T> T fromJson(String json, TypeReference<T> typeRef) {
        return readJson(CAMEL_MAPPER, json, typeRef);
    }

    /**
     * 使用 snake_case 策略反序列化 JSON 字符串。
     */
    public static <T> T fromSnakeJson(String json, Class<T> clazz) {
        return readJson(SNAKE_MAPPER, json, clazz);
    }

    /**
     * 使用 snake_case 策略反序列化泛型 JSON 字符串。
     */
    public static <T> T fromSnakeJson(String json, TypeReference<T> typeRef) {
        return readJson(SNAKE_MAPPER, json, typeRef);
    }

    private static String writeJson(ObjectMapper mapper, Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("JSON 序列化失败: " + ex.getMessage(), ex);
        }
    }

    private static <T> T readJson(ObjectMapper mapper, String json, Class<T> clazz) {
        try {
            return mapper.readValue(json, clazz);
        } catch (JsonProcessingException ex) {
            throw new IllegalArgumentException("JSON 反序列化失败: " + ex.getMessage(), ex);
        }
    }

    private static <T> T readJson(ObjectMapper mapper, String json, TypeReference<T> typeRef) {
        try {
            return mapper.readValue(json, typeRef);
        } catch (JsonProcessingException ex) {
            throw new IllegalArgumentException("JSON 反序列化失败: " + ex.getMessage(), ex);
        }
    }
}
