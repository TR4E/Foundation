package me.trae.foundation.database.postgres;

import lombok.Getter;
import org.jooq.Field;
import org.jooq.Record;
import org.jooq.Table;

import java.util.List;
import java.util.Map;
import java.util.function.Function;

@Getter
public final class PostgresSchema<Key, Value> {

    private final Table<Record> table;
    private final Field<Key> keyField;
    private final Field<String> tenantField;
    private final List<Field<?>> fields;
    private final Function<Value, Map<Field<?>, Object>> encoder;
    private final Function<Record, Value> decoder;

    public PostgresSchema(final Table<Record> table, final Field<Key> keyField, final Field<String> tenantField, final List<Field<?>> fields, final Function<Value, Map<Field<?>, Object>> encoder, final Function<Record, Value> decoder) {
        this.table = table;
        this.keyField = keyField;
        this.tenantField = tenantField;
        this.fields = List.copyOf(fields);
        this.encoder = encoder;
        this.decoder = decoder;
    }

    public Map<Field<?>, Object> encode(final Value value) {
        return this.encoder.apply(value);
    }

    public Value decode(final Record record) {
        return this.decoder.apply(record);
    }
}