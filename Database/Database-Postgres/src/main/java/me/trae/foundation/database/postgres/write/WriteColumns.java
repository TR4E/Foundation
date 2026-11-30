package me.trae.foundation.database.postgres.write;

import me.trae.foundation.database.api.exception.QueryException;
import me.trae.foundation.database.api.property.Property;
import me.trae.foundation.database.api.write.Write;
import me.trae.foundation.database.api.write.change.Change;
import me.trae.foundation.database.api.write.change.ChangeType;
import me.trae.foundation.database.api.write.change.Decrement;
import me.trae.foundation.database.postgres.schema.ColumnTypes;
import me.trae.foundation.database.postgres.value.PostgresValues;
import org.jooq.Field;
import org.jooq.impl.DSL;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class WriteColumns {

    private final LinkedHashMap<String, Property<?, ?>> columnMap = new LinkedHashMap<>();

    public WriteColumns(final List<Property<?, ?>> properties) {
        properties.forEach(property -> this.columnMap.put(property.getColumn(), property));
    }

    public Map<Field<?>, Object> values(final Write write) {
        final LinkedHashMap<Field<?>, Object> values = new LinkedHashMap<>();

        write.getChanges().forEach(change -> this.put(values, change));

        return values;
    }

    public Field<?> column(final Change change) {
        if (change.getType() == ChangeType.INCREMENT) {
            return DSL.field(DSL.name(change.getColumn()), Long.class);
        }

        return DSL.field(DSL.name(change.getColumn()));
    }

    public Object value(final Change change) {
        this.reject(change);

        if (change.getType() == ChangeType.INCREMENT) {
            return Long.class.cast(change.getValue());
        }

        return PostgresValues.write(this.serialized(change.getColumn(), change.getValue()));
    }

    public String type(final String column) {
        final Property<?, ?> property = this.columnMap.get(column);

        if (property == null) {
            throw new QueryException("No property is registered for column %s".formatted(column));
        }

        return ColumnTypes.get(property);
    }

    public Object stored(final String column, final Object value) {
        if (value == null) {
            return null;
        }

        return PostgresValues.write(this.serialized(column, value));
    }

    private void put(final LinkedHashMap<Field<?>, Object> values, final Change change) {
        this.reject(change);

        if (change.getValue() instanceof final Decrement decrement) {
            final Field<Long> field = DSL.field(DSL.name(change.getColumn()), Long.class);

            values.put(field, DSL.coalesce(field, 0L).sub(decrement.getDelta()));
            return;
        }

        if (change.getType() == ChangeType.INCREMENT) {
            final Field<Long> field = DSL.field(DSL.name(change.getColumn()), Long.class);

            values.put(field, DSL.coalesce(field, 0L).add(Long.class.cast(change.getValue())));
            return;
        }

        values.put(DSL.field(DSL.name(change.getColumn())), PostgresValues.write(this.serialized(change.getColumn(), change.getValue())));
    }

    private void reject(final Change change) {
        if (change.getType() != ChangeType.ADD && change.getType() != ChangeType.REMOVE) {
            return;
        }

        throw new QueryException("%s on column %s has no Postgres form, use a child entity".formatted(change.getType(), change.getColumn()));
    }

    private Object serialized(final String column, final Object value) {
        final Property<?, ?> property = this.columnMap.get(column);

        return property == null ? value : serialize(property, value);
    }

    private static <Owner, Value> Object serialize(final Property<Owner, Value> property, final Object value) {
        return property.getConverter() == null ? value : property.getConverter().serialize(property.getType().cast(value));
    }
}