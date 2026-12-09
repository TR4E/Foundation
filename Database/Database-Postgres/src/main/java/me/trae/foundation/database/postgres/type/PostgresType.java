package me.trae.foundation.database.postgres.type;

import com.esotericsoftware.kryo.Kryo;
import com.esotericsoftware.kryo.io.Input;
import com.esotericsoftware.kryo.io.Output;
import com.esotericsoftware.kryo.util.Pool;
import lombok.experimental.UtilityClass;
import me.trae.foundation.database.api.property.Property;
import org.jooq.DataType;
import org.jooq.JSONB;
import org.jooq.impl.SQLDataType;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.cfg.DateTimeFeature;
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.json.JsonMapper;

import java.lang.reflect.Array;
import java.lang.reflect.Modifier;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@UtilityClass
public final class PostgresType {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder()
            .disable(DateTimeFeature.ADJUST_DATES_TO_CONTEXT_TIME_ZONE)
            .disable(DateTimeFeature.WRITE_DATES_WITH_CONTEXT_TIME_ZONE)
            .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
            .enable(JsonNodeFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .build();

    private static final Map<Class<?>, DataType<?>> TYPES = Map.ofEntries(
            Map.entry(UUID.class, SQLDataType.UUID),
            Map.entry(String.class, SQLDataType.VARCHAR),

            Map.entry(Boolean.class, SQLDataType.BOOLEAN),
            Map.entry(boolean.class, SQLDataType.BOOLEAN),

            Map.entry(Byte.class, SQLDataType.SMALLINT),
            Map.entry(byte.class, SQLDataType.SMALLINT),

            Map.entry(Short.class, SQLDataType.SMALLINT),
            Map.entry(short.class, SQLDataType.SMALLINT),

            Map.entry(Integer.class, SQLDataType.INTEGER),
            Map.entry(int.class, SQLDataType.INTEGER),

            Map.entry(Long.class, SQLDataType.BIGINT),
            Map.entry(long.class, SQLDataType.BIGINT),

            Map.entry(Float.class, SQLDataType.REAL),
            Map.entry(float.class, SQLDataType.REAL),

            Map.entry(Double.class, SQLDataType.DOUBLE),
            Map.entry(double.class, SQLDataType.DOUBLE),

            Map.entry(BigDecimal.class, SQLDataType.DECIMAL),
            Map.entry(BigInteger.class, SQLDataType.DECIMAL_INTEGER),

            Map.entry(Instant.class, SQLDataType.INSTANT),
            Map.entry(LocalDate.class, SQLDataType.LOCALDATE),
            Map.entry(LocalDateTime.class, SQLDataType.LOCALDATETIME),
            Map.entry(LocalTime.class, SQLDataType.LOCALTIME),
            Map.entry(OffsetDateTime.class, SQLDataType.OFFSETDATETIME),

            Map.entry(byte[].class, SQLDataType.VARBINARY)
    );

    private static final Pool<Kryo> KRYO_POOL = new Pool<>(true, false, 64) {

        @Override
        protected Kryo create() {
            final Kryo kryo = new Kryo();

            kryo.setRegistrationRequired(false);
            kryo.setReferences(true);

            return kryo;
        }
    };

    public static boolean isCollection(final Class<?> type) {
        return List.class.isAssignableFrom(type) || Set.class.isAssignableFrom(type) || Map.class.isAssignableFrom(type);
    }

    public static Object encode(final Property<?, ?> property, final DataType<?> dataType, final Object value) {
        if (value == null) {
            return null;
        }

        if (property.getElementType() != null && dataType.isArray()) {
            final Collection<?> collection = Collection.class.cast(value);

            final Object[] elements = Object[].class.cast(Array.newInstance(dataType.getArrayComponentType(), collection.size()));

            int index = 0;

            for (final Object element : collection) {
                elements[index++] = element instanceof final Byte number ? Short.valueOf(number.shortValue()) : encode(element);
            }

            return elements;
        }

        if (dataType.getType() == JSONB.class) {
            try {
                final Object jsonValue = property.getKeyType() == null ? value : encodeMap(Map.class.cast(value));

                return encodeJson(jsonValue);
            } catch (final JacksonException exception) {
                throw new IllegalArgumentException("Failed to encode JSONB property %s".formatted(property.getFieldName()), exception);
            }
        }

        return encode(value);
    }

    public static Object encode(final Object value) {
        if (value instanceof final Enum<?> enumValue) {
            return enumValue.name();
        }

        if (value == null || !isCollection(value.getClass())) {
            return value;
        }

        final Kryo kryo = KRYO_POOL.obtain();

        try (final Output output = new Output(512, -1)) {
            kryo.writeClassAndObject(output, normalize(value));

            return output.toBytes();
        } finally {
            kryo.reset();

            KRYO_POOL.free(kryo);
        }
    }

    public static JSONB encodeJson(final Object value) {
        return JSONB.valueOf(JSON_MAPPER.writeValueAsString(value));
    }

    public static Object decodeTyped(final Property<?, ?> property, final Object value) {
        if (value == null) {
            return null;
        }

        if (value instanceof final JSONB json) {
            try {
                return decodeJson(property, json.data());
            } catch (final JacksonException exception) {
                throw new IllegalArgumentException("Failed to decode JSONB property %s".formatted(property.getFieldName()), exception);
            }
        }

        final Class<?> elementType = property.getElementType();

        final Object[] elements = Object[].class.cast(value);

        final Collection<Object> collection = property.getStoredType() == Set.class ? new LinkedHashSet<>() : new ArrayList<>(elements.length);

        for (final Object element : elements) {
            collection.add(decodeElement(elementType, element));
        }

        return collection;
    }

    public static <Value> Value decode(final byte[] bytes, final Class<Value> type) {
        if (bytes == null) {
            return null;
        }

        final Kryo kryo = KRYO_POOL.obtain();

        try (final Input input = new Input(bytes)) {
            return type.cast(kryo.readClassAndObject(input));
        } finally {
            kryo.reset();

            KRYO_POOL.free(kryo);
        }
    }

    public static DataType<?> resolveProperty(final Property<?, ?> property) {
        final Class<?> elementType = property.getElementType();
        if (elementType != null) {
            final DataType<?> elementDataType = elementType.isEnum() ? SQLDataType.VARCHAR : TYPES.get(elementType);

            if (elementDataType != null && elementType != byte[].class) {
                return elementDataType.getArrayDataType();
            }

            return resolveJson(elementType);
        }

        if (property.getKeyType() != null) {
            resolveJson(property.getKeyType());

            return resolveJson(property.getMapValueType());
        }

        final Class<?> storedType = property.getStoredType();

        if (TYPES.containsKey(storedType) || isCollection(storedType) || storedType.isEnum()) {
            return resolve(storedType);
        }

        return resolveJson(storedType);
    }

    public static DataType<?> resolve(final Class<?> type) {
        final DataType<?> dataType = TYPES.get(type);
        if (dataType != null) {
            return dataType;
        }

        if (isCollection(type)) {
            if (!type.isAssignableFrom(ArrayList.class) && !type.isAssignableFrom(LinkedHashSet.class) && !type.isAssignableFrom(LinkedHashMap.class)) {
                throw new IllegalArgumentException("Unsupported concrete collection type %s".formatted(type.getName()));
            }

            return SQLDataType.VARBINARY;
        }

        if (type.isEnum()) {
            return SQLDataType.VARCHAR;
        }

        throw new IllegalArgumentException("Unsupported Postgres property type %s".formatted(type.getName()));
    }

    private static Object normalize(final Object value) {
        if (value instanceof final List<?> list) {
            final List<Object> result = new ArrayList<>(list.size());

            list.forEach(entry -> result.add(normalize(entry)));

            return result;
        }

        if (value instanceof final Set<?> set) {
            final Set<Object> result = new LinkedHashSet<>();

            set.forEach(entry -> result.add(normalize(entry)));

            return result;
        }

        if (value instanceof final Map<?, ?> map) {
            final Map<Object, Object> result = new LinkedHashMap<>();

            map.forEach((key, entry) -> result.put(normalize(key), normalize(entry)));

            return result;
        }

        return value;
    }

    private static DataType<?> resolveJson(final Class<?> type) {
        if (type == Object.class || type.isPrimitive() || Collection.class.isAssignableFrom(type) || Map.class.isAssignableFrom(type)
                || (!type.isArray() && !type.isEnum() && Modifier.isAbstract(type.getModifiers()))) {
            throw new IllegalArgumentException("Unsupported Postgres JSONB type %s".formatted(type.getTypeName()));
        }

        return SQLDataType.JSONB;
    }

    private static Object decodeElement(final Class<?> elementType, final Object value) {
        if (value == null) {
            return null;
        }

        if (elementType == Byte.class) {
            return Byte.valueOf(value.toString());
        }

        if (elementType.isEnum()) {
            for (final Object constant : elementType.getEnumConstants()) {
                if (Enum.class.cast(constant).name().equals(value)) {
                    return constant;
                }
            }

            throw new IllegalArgumentException("Unknown enum constant %s.%s".formatted(elementType.getName(), value));
        }

        return elementType.cast(value);
    }

    private static List<List<Object>> encodeMap(final Map<?, ?> map) {
        final List<List<Object>> entries = new ArrayList<>(map.size());

        map.forEach((key, value) -> entries.add(Arrays.asList(key, value)));

        return entries;
    }

    private static Object decodeJson(final Property<?, ?> property, final String json) {
        if (property.getKeyType() != null) {
            final Map<Object, Object> map = new LinkedHashMap<>();
            final JsonNode entries = JSON_MAPPER.readTree(json);

            if (!entries.isArray()) {
                throw new IllegalArgumentException("Expected a JSON array for map property %s".formatted(property.getFieldName()));
            }

            for (final JsonNode entry : entries) {
                if (!entry.isArray() || entry.size() != 2) {
                    throw new IllegalArgumentException("Expected a key and value for map property %s".formatted(property.getFieldName()));
                }

                final Object key = JSON_MAPPER.treeToValue(entry.get(0), property.getKeyType());
                final Object value = JSON_MAPPER.treeToValue(entry.get(1), property.getMapValueType());

                map.put(key, value);
            }

            return map;
        }

        if (property.getElementType() != null) {
            final JavaType type = JSON_MAPPER.getTypeFactory().constructCollectionType(
                    property.getStoredType() == Set.class ? LinkedHashSet.class : ArrayList.class,
                    property.getElementType()
            );

            return JSON_MAPPER.readValue(json, type);
        }

        return JSON_MAPPER.readValue(json, property.getStoredType());
    }
}