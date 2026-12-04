package me.trae.foundation.database.postgres.type;

import com.esotericsoftware.kryo.Kryo;
import com.esotericsoftware.kryo.io.Input;
import com.esotericsoftware.kryo.io.Output;
import com.esotericsoftware.kryo.util.Pool;
import lombok.experimental.UtilityClass;
import org.jooq.DataType;
import org.jooq.impl.SQLDataType;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@UtilityClass
public final class PostgresType {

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
}