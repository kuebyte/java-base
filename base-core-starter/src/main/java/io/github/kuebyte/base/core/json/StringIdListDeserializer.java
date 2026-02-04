package io.github.kuebyte.base.core.json;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.BeanProperty;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.deser.ContextualDeserializer;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.NavigableSet;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;

/**
 * 64 位整数 ID 集合反序列化器：同时支持 {@code List<Long>}、{@code Set<Long>} 与 {@code Collection<Long>}，
 * 接受字符串与数字混合数组，并自动过滤其中的 {@code null} 与空白字符串元素。
 */
public class StringIdListDeserializer extends JsonDeserializer<Collection<Long>> implements ContextualDeserializer {

    private static final StringIdDeserializer ELEMENT_DESERIALIZER = new StringIdDeserializer();

    private final Class<?> targetCollectionType;

    public StringIdListDeserializer() {
        this(List.class);
    }

    private StringIdListDeserializer(Class<?> targetCollectionType) {
        this.targetCollectionType = targetCollectionType != null ? targetCollectionType : List.class;
    }

    @Override
    public JsonDeserializer<?> createContextual(DeserializationContext ctxt, BeanProperty property) {
        JavaType type = property != null ? property.getType() : ctxt.getContextualType();
        if (type == null) {
            return this;
        }
        Class<?> rawClass = type.getRawClass();
        if (rawClass == null || rawClass.equals(this.targetCollectionType)) {
            return this;
        }
        return new StringIdListDeserializer(rawClass);
    }

    @Override
    @SuppressWarnings("unchecked")
    public Collection<Long> deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
        JsonToken token = p.currentToken();
        if (token == null || token == JsonToken.VALUE_NULL) {
            return null;
        }
        if (token != JsonToken.START_ARRAY) {
            return (Collection<Long>) ctxt.handleUnexpectedToken(targetCollectionType, p);
        }
        Collection<Long> result = createCollection();
        while (p.nextToken() != JsonToken.END_ARRAY) {
            Long id = ELEMENT_DESERIALIZER.deserialize(p, ctxt);
            if (id != null) {
                result.add(id);
            }
        }
        return result;
    }

    private Collection<Long> createCollection() {
        if (NavigableSet.class.isAssignableFrom(targetCollectionType)
                || SortedSet.class.isAssignableFrom(targetCollectionType)) {
            return new TreeSet<>();
        }
        if (Set.class.isAssignableFrom(targetCollectionType)) {
            return new LinkedHashSet<>();
        }
        return new ArrayList<>();
    }
}
