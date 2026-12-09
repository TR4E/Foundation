package me.trae.foundation.database.api.codec;

import lombok.experimental.UtilityClass;
import me.trae.foundation.database.api.property.Property;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.cfg.DateTimeFeature;
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@UtilityClass
public final class JsonCodec {

    private static final JsonMapper MAPPER = JsonMapper.builder().disable(DateTimeFeature.ADJUST_DATES_TO_CONTEXT_TIME_ZONE).disable(DateTimeFeature.WRITE_DATES_WITH_CONTEXT_TIME_ZONE).disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES).enable(JsonNodeFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();

    public static String encode(final Property<?, ?> property, final Object value) {
        return encode(representation(property, value));
    }

    public static String encode(final Object value) {
        return MAPPER.writeValueAsString(value);
    }

    public static Object decode(final Property<?, ?> property, final String json) {
        if (property.getKeyType() != null) {
            final LinkedHashMap<Object, Object> map = new LinkedHashMap<>();
            final JsonNode entries = MAPPER.readTree(json);

            if (!entries.isArray()) {
                throw new IllegalArgumentException("Expected a JSON array for map property %s".formatted(property.getFieldName()));
            }

            for (final JsonNode entry : entries) {
                if (!entry.isArray() || entry.size() != 2) {
                    throw new IllegalArgumentException("Expected a key and value for map property %s".formatted(property.getFieldName()));
                }

                final Object key = MAPPER.treeToValue(entry.get(0), property.getKeyType());
                final Object value = MAPPER.treeToValue(entry.get(1), property.getMapValueType());

                map.put(key, value);
            }

            return map;
        }

        if (property.getElementType() != null) {
            final JavaType type = MAPPER.getTypeFactory().constructCollectionType(property.getStoredType() == Set.class ? LinkedHashSet.class : ArrayList.class, property.getElementType());

            return MAPPER.readValue(json, type);
        }

        return MAPPER.readValue(json, property.getStoredType());
    }

    public static JsonNode tree(final Property<?, ?> property, final Object value) {
        return tree(representation(property, value));
    }

    public static JsonNode tree(final Object value) {
        return MAPPER.readTree(MAPPER.writeValueAsBytes(value));
    }

    public static <Value> Value copy(final Object value, final Class<Value> type) {
        final Value copy = MAPPER.readValue(MAPPER.writeValueAsBytes(value), type);

        if (copy == null || copy == value) {
            throw new IllegalArgumentException("JSON mapping did not produce a detached %s value".formatted(type.getName()));
        }

        return copy;
    }

    private static Object representation(final Property<?, ?> property, final Object value) {
        if (property.getKeyType() == null || value == null) {
            return value;
        }

        final Map<?, ?> map = Map.class.cast(value);
        final List<List<Object>> entries = new ArrayList<>(map.size());

        map.forEach((key, entry) -> entries.add(Arrays.asList(key, entry)));

        return entries;
    }
}