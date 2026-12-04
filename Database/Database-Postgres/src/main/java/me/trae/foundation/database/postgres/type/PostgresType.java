package me.trae.foundation.database.postgres.type;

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
import java.util.Map;
import java.util.UUID;

@UtilityClass
public final class PostgresType {

    private static final Map<Class<?>, DataType<?>> TYPES = Map.ofEntries(
            Map.entry(UUID.class, SQLDataType.UUID),
            Map.entry(String.class, SQLDataType.CLOB),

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

    public static DataType<?> resolve(final Class<?> type) {
        final DataType<?> dataType = TYPES.get(type);
        if (dataType != null) {
            return dataType;
        }

        if (type.isEnum()) {
            return SQLDataType.CLOB;
        }

        throw new IllegalArgumentException("Unsupported Postgres property type %s".formatted(type.getName()));
    }
}