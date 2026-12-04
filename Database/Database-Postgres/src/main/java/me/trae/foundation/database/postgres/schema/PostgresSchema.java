package me.trae.foundation.database.postgres.schema;

import lombok.Getter;
import me.trae.foundation.database.api.converter.ValueConverter;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.index.IndexType;
import me.trae.foundation.database.api.property.Property;
import me.trae.foundation.database.api.property.PropertyTag;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.postgres.driver.PostgresDriver;
import me.trae.foundation.database.postgres.type.PostgresType;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.Record;
import org.jooq.Table;
import org.jooq.impl.DSL;
import org.jooq.impl.SQLDataType;

import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

@Getter
public final class PostgresSchema<E extends Entity> {

    private final Field<UUID> keyField = DSL.field(DSL.name("id"), SQLDataType.UUID.nullable(false));

    private final Field<Long> revisionField = DSL.field(DSL.name("revision"), SQLDataType.BIGINT.nullable(false).defaultValue(1L));

    private final Field<String> tenantField = DSL.field(DSL.name("tenant"), SQLDataType.VARCHAR.nullable(false));

    private final Class<E> entityType;

    private final String schema, tableName;

    private final TenantScope tenantScope;

    private final Table<Record> table;

    private final Map<String, Property<E, ?>> propertyMap;
    private final Map<String, Field<?>> propertyFieldMap;

    private final List<Field<?>> fields;

    private final Constructor<E> constructor;

    public PostgresSchema(final Class<E> entityType, final String schema, final String tableName, final TenantScope tenantScope, final Map<String, Property<E, ?>> propertyMap) {
        if (tenantScope == null) {
            throw new IllegalArgumentException("Invalid tenant scope");
        }

        this.entityType = entityType;
        this.schema = schema;
        this.tableName = tableName.toLowerCase(Locale.ROOT);
        this.tenantScope = tenantScope;

        this.table = DSL.table(DSL.name(this.schema, this.tableName));

        final Map<String, Property<E, ?>> persistentProperties = new LinkedHashMap<>();
        final Map<String, Field<?>> propertyFields = new LinkedHashMap<>();

        for (final Map.Entry<String, Property<E, ?>> entry : propertyMap.entrySet()) {
            final String name = entry.getKey();
            final Property<E, ?> property = entry.getValue();

            if (property.hasTag(PropertyTag.MEMORY)) {
                if (property.getIndexType() != null) {
                    throw new IllegalArgumentException("Memory property %s cannot have a Postgres index".formatted(name));
                }

                continue;
            }

            if (name.equals("id") || name.equals("revision") || name.equals("tenant")) {
                throw new IllegalArgumentException("Reserved Postgres property name %s".formatted(name));
            }

            persistentProperties.put(name, property);

            propertyFields.put(name, DSL.field(DSL.name(name), PostgresType.resolve(property.getStoredType())));
        }

        this.propertyMap = Map.copyOf(persistentProperties);
        this.propertyFieldMap = Map.copyOf(propertyFields);

        final List<Field<?>> fields = new ArrayList<>();

        fields.add(this.keyField);
        fields.add(this.revisionField);

        if (this.tenantScope == TenantScope.ISOLATED) {
            fields.add(this.tenantField);
        }

        fields.addAll(propertyFields.values());

        this.fields = List.copyOf(fields);

        try {
            this.constructor = entityType.getDeclaredConstructor(UUID.class);

            this.constructor.setAccessible(true);
        } catch (final ReflectiveOperationException exception) {
            throw new IllegalStateException("Failed to resolve constructor for %s".formatted(entityType.getSimpleName()), exception);
        }
    }

    public void initialize(final PostgresDriver postgresDriver) {
        postgresDriver.getContext().transaction(configuration -> {
            final DSLContext context = DSL.using(configuration);

            context.execute("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", "schema:%s".formatted(this.schema));

            context.createSchemaIfNotExists(DSL.name(this.schema)).execute();

            final List<Field<?>> primaryKeys = this.tenantScope == TenantScope.ISOLATED ? List.of(this.tenantField, this.keyField) : List.of(this.keyField);

            context.createTableIfNotExists(this.table).columns(this.fields).primaryKey(primaryKeys).execute();

            this.validateTenantScope(context);

            for (final Field<?> field : this.propertyFieldMap.values()) {
                context.alterTable(this.table).addColumnIfNotExists(field.getQualifiedName(), field.getDataType()).execute();
            }

            this.propertyMap.forEach((name, property) -> {
                final IndexType indexType = property.getIndexType();

                if (indexType != null) {
                    this.createIndex(context, name, indexType);
                }
            });
        });
    }

    private void validateTenantScope(final DSLContext context) {
        final boolean isolated = this.tenantScope == TenantScope.ISOLATED;

        final Record tenantColumn = context.fetchOne("""
                SELECT is_nullable
                FROM information_schema.columns
                WHERE table_schema = ?
                  AND table_name = ?
                  AND column_name = 'tenant'
                """, this.schema, this.tableName);

        if (isolated == (tenantColumn == null)) {
            throw new IllegalStateException("Tenant scope mismatch for %s.%s".formatted(this.schema, this.tableName));
        }

        if (isolated && !"NO".equals(tenantColumn.get("is_nullable", String.class))) {
            throw new IllegalStateException("Tenant column must not be nullable for %s.%s".formatted(this.schema, this.tableName));
        }

        final List<String> primaryKeys = context.fetch("""
                SELECT kcu.column_name
                FROM information_schema.table_constraints tc
                JOIN information_schema.key_column_usage kcu
                  ON tc.constraint_catalog = kcu.constraint_catalog
                 AND tc.constraint_schema = kcu.constraint_schema
                 AND tc.constraint_name = kcu.constraint_name
                 AND tc.table_schema = kcu.table_schema
                 AND tc.table_name = kcu.table_name
                WHERE tc.constraint_type = 'PRIMARY KEY'
                  AND tc.table_schema = ?
                  AND tc.table_name = ?
                ORDER BY kcu.ordinal_position
                """, this.schema, this.tableName).getValues("column_name", String.class);

        final List<String> expectedPrimaryKeys = isolated ? List.of("tenant", "id") : List.of("id");

        if (!expectedPrimaryKeys.equals(primaryKeys)) {
            throw new IllegalStateException("Invalid primary key for %s.%s, expected %s but found %s".formatted(this.schema, this.tableName, expectedPrimaryKeys, primaryKeys));
        }
    }

    private void createIndex(final DSLContext context, final String name, final IndexType indexType) {
        final boolean unique = indexType == IndexType.UNIQUE;

        final boolean tenantIndexed = this.tenantScope == TenantScope.ISOLATED && (unique || indexType == IndexType.BTREE);

        final String method = unique ? "btree" : indexType.name().toLowerCase(Locale.ROOT);

        final String identity = "%s:%s:%s:%s:%s".formatted(this.schema, this.tableName, name, indexType, this.tenantScope);

        final String indexName = "idx_%s".formatted(UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8)).toString().replace("-", ""));

        final String columns = tenantIndexed ? "%s, %s".formatted(context.render(DSL.name("tenant")), context.render(DSL.name(name))) : context.render(DSL.name(name));

        context.execute("CREATE %sINDEX IF NOT EXISTS %s ON %s USING %s (%s)".formatted(
                unique ? "UNIQUE " : "",
                context.render(DSL.name(indexName)),
                context.render(this.table),
                method,
                columns
        ));
    }

    public Map<Field<?>, Object> encode(final E entity) {
        final Map<Field<?>, Object> values = new HashMap<>();

        this.propertyMap.forEach((name, property) -> {
            values.put(this.propertyFieldMap.get(name), this.encodeValue(property, property.get(entity)));
        });

        return values;
    }

    public Map<Field<?>, Object> encodeChanges(final Map<String, Object> changes) {
        final Map<Field<?>, Object> values = new HashMap<>();

        changes.forEach((name, value) -> {
            final Field<?> field = this.propertyFieldMap.get(name);
            if (field == null) {
                return;
            }

            values.put(field, this.encodeValue(this.propertyMap.get(name), value));
        });

        return values;
    }

    private <Value> void decodeProperty(final E entity, final Property<E, Value> property, final Record record, final Field<?> field) {
        final ValueConverter<Value, ?> valueConverter = property.getValueConverter();

        if (valueConverter != null) {
            property.set(entity, this.deserialize(valueConverter, record, field));

            return;
        }

        property.set(entity, this.decodeValue(property.getValueType(), record, field));
    }

    private Object encodeValue(final Property<E, ?> property, final Object value) {
        if (value == null) {
            return null;
        }

        final ValueConverter<?, ?> valueConverter = property.getValueConverter();

        if (valueConverter != null) {
            return PostgresType.encode(this.serialize(valueConverter, value));
        }

        return PostgresType.encode(value);
    }

    private <Value, Stored> Stored serialize(final ValueConverter<Value, Stored> valueConverter, final Object value) {
        return valueConverter.serialize(valueConverter.getValueType().cast(value));
    }

    private <Value, Stored> Value deserialize(final ValueConverter<Value, Stored> valueConverter, final Record record, final Field<?> field) {
        final Stored stored = this.decodeValue(valueConverter.getStoredType(), record, field);

        if (stored == null) {
            return null;
        }

        return valueConverter.deserialize(stored);
    }

    private <Value> Value decodeValue(final Class<Value> valueType, final Record record, final Field<?> field) {
        if (PostgresType.isCollection(valueType)) {
            return PostgresType.decode(record.get(field.getQualifiedName(), byte[].class), valueType);
        }

        return record.get(field.getQualifiedName(), valueType);
    }

    public Object encodeValue(final String name, final Object value) {
        final Property<E, ?> property = this.propertyMap.get(name);

        if (property == null) {
            throw new IllegalArgumentException("Unknown persistent property %s".formatted(name));
        }

        return this.encodeValue(property, value);
    }

    public E decode(final Record record) {
        try {
            final E entity = this.constructor.newInstance(record.get(this.keyField));

            this.propertyMap.forEach((name, property) -> {
                this.decodeProperty(entity, property, record, this.propertyFieldMap.get(name));
            });

            return entity;
        } catch (final ReflectiveOperationException exception) {
            throw new IllegalStateException("Failed to construct %s".formatted(this.entityType.getSimpleName()), exception);
        }
    }
}