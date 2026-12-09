package me.trae.foundation.database.postgres.schema;

import lombok.Getter;
import me.trae.foundation.database.api.converter.ValueConverter;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.index.IndexType;
import me.trae.foundation.database.api.property.Property;
import me.trae.foundation.database.api.property.PropertyTag;
import me.trae.foundation.database.api.query.Condition.Operator;
import me.trae.foundation.database.api.query.Query;
import me.trae.foundation.database.api.query.Sort;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.postgres.driver.PostgresDriver;
import me.trae.foundation.database.postgres.type.PostgresType;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.JSONB;
import org.jooq.Record;
import org.jooq.SortField;
import org.jooq.Table;
import org.jooq.impl.DSL;
import org.jooq.impl.SQLDataType;

import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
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

            propertyFields.put(name, DSL.field(DSL.name(name), PostgresType.resolveProperty(property)));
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

                this.validateColumnType(context, field);
            }

            this.propertyMap.forEach((name, property) -> {
                final IndexType indexType = property.getIndexType();

                if (indexType != null) {
                    this.createIndex(context, name, indexType);
                }
            });
        });
    }

    public Map<Field<?>, Object> encode(final E entity) {
        final Map<Field<?>, Object> values = new HashMap<>();

        this.propertyMap.forEach((name, property) -> {
            final Field<?> field = this.propertyFieldMap.get(name);

            values.put(field, this.encodeValue(property, field, property.get(entity)));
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

            values.put(field, this.encodeValue(this.propertyMap.get(name), field, value));
        });

        return values;
    }

    public Object encodeValue(final String name, final Object value) {
        final Property<E, ?> property = this.propertyMap.get(name);
        if (property == null) {
            throw new IllegalArgumentException("Unknown persistent property %s".formatted(name));
        }

        return this.encodeValue(property, this.propertyFieldMap.get(name), value);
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

    public Condition condition(final Query.Filter<E> filter) {
        final Property<E, ?> property = filter.property();

        final Field<?> field = this.queryField(property);

        final Operator operator = filter.condition().getOperator();

        final List<Object> operands = filter.condition().getOperands();

        if (filter.condition().getFieldType() != null) {
            if (field.getType() != JSONB.class) {
                throw new IllegalArgumentException("JSON paths require a JSONB property");
            }

            return this.jsonPathCondition(field, filter, operands);
        }

        if (operator == Operator.IS_NULL || operator == Operator.IS_NOT_NULL) {
            return operator == Operator.IS_NULL ? field.isNull() : field.isNotNull();
        }

        if (PostgresType.isCollection(property.getStoredType()) && property.getElementType() == null && property.getKeyType() == null) {
            throw new IllegalArgumentException("Opaque BYTEA collection %s supports only null conditions".formatted(property.getFieldName()));
        }

        if (property.getElementType() != null && field.getDataType().isArray()) {
            return this.arrayCondition(property, field, operator, operands);
        }

        if (field.getType() == JSONB.class && (property.getElementType() != null || property.getKeyType() != null)) {
            return this.jsonCollectionCondition(property, field, operator, operands);
        }

        return this.scalarCondition(property, field, operator, operands);
    }

    public SortField<?> sort(final Query.Order<E> order) {
        final Field<?> field = collate(this.queryField(order.property()));

        return (order.sort() == Sort.ASCENDING ? field.asc() : field.desc()).nullsLast();
    }

    private Field<?> queryField(final Property<E, ?> property) {
        final String name = property.getFieldName();

        if (this.propertyMap.get(name) != property) {
            throw new IllegalArgumentException("Property %s is not persistent in this PostgreSQL schema".formatted(name));
        }

        return this.propertyFieldMap.get(name);
    }

    private <Value> Condition scalarCondition(final Property<E, ?> property, final Field<Value> field, final Operator operator, final List<Object> operands) {
        if (operator == Operator.CONTAINS || operator == Operator.STARTS_WITH || operator == Operator.ENDS_WITH) {
            return stringCondition(field, operator, String.class.cast(operands.getFirst()));
        }

        final List<Field<Value>> values = operands.stream().<Field<Value>>map(value -> {
            final Object encoded = this.encodeValue(property, field, value);
            if (encoded == null) {
                throw new IllegalArgumentException("A non-null query operand encoded as SQL NULL for %s".formatted(property.getFieldName()));
            }

            return DSL.val(encoded, field.getDataType());
        }).toList();

        return comparison(collate(field), operator, values);
    }

    private Condition arrayCondition(final Property<E, ?> property, final Field<?> field, final Operator operator, final List<Object> operands) {
        if (operator == Operator.IS_EMPTY || operator == Operator.IS_NOT_EMPTY) {
            return DSL.condition(operator == Operator.IS_EMPTY ? "cardinality({0}) = 0" : "cardinality({0}) > 0", field);
        }

        if (operator == Operator.EQUAL || operator == Operator.NOT_EQUAL) {
            if (property.getValueType() != Set.class) {
                return this.scalarCondition(property, field, operator, operands);
            }

            final Set<?> values = Set.class.cast(operands.getFirst());

            final List<?> nonNull = values.stream().filter(value -> value != null).toList();

            final Field<?> encoded = this.arrayValue(property, field, nonNull);

            final boolean hasNull = values.stream().anyMatch(value -> value == null);

            final Condition equal = DSL.condition("{0} @> {1} and {0} <@ {1}", field, encoded);

            final Condition nullMatch = DSL.condition(hasNull ? "array_position({0}, null) is not null" : "array_position({0}, null) is null", field);

            final Condition includes = hasNull ? DSL.condition("array_remove({0}, null) @> {1} and array_remove({0}, null) <@ {1}", field, encoded) : equal;

            return field.isNotNull().and(operator == Operator.EQUAL ? includes.and(nullMatch) : includes.and(nullMatch).not());
        }

        final List<Object> nonNull = operands.stream().filter(value -> value != null).toList();

        final Field<?> encoded = this.arrayValue(property, field, nonNull);

        final Condition nullMatch = DSL.condition("array_position({0}, null) is not null", field);

        if (operator == Operator.CONTAINS_ANY) {
            final Condition overlap = DSL.condition("{0} && {1}", field, encoded);

            return operands.size() == nonNull.size() ? overlap : overlap.or(nullMatch);
        }

        final Condition contains = DSL.condition("{0} @> {1}", field, encoded);

        return operands.size() == nonNull.size() ? contains : contains.and(nullMatch);
    }

    private Field<?> arrayValue(final Property<E, ?> property, final Field<?> field, final List<?> values) {
        return DSL.val(this.encodeValue(property, field, values), field.getDataType());
    }

    private Condition jsonCollectionCondition(final Property<E, ?> property, final Field<?> field, final Operator operator, final List<Object> operands) {
        if (operator == Operator.IS_EMPTY || operator == Operator.IS_NOT_EMPTY) {
            return DSL.condition(operator == Operator.IS_EMPTY ? "jsonb_array_length({0}) = 0" : "jsonb_array_length({0}) > 0", field);
        }

        if (operator == Operator.EQUAL || operator == Operator.NOT_EQUAL) {
            if (property.getValueType() == List.class) {
                return this.scalarCondition(property, field, operator, operands);
            }

            final Field<?> encoded = DSL.val(this.encodeValue(property, field, operands.getFirst()), field.getDataType());

            final Condition equal = property.getKeyType() == null ? jsonSubset(field, encoded).and(jsonSubset(encoded, field)) : DSL.condition("array(select entry from jsonb_array_elements({0}) as source(entry) order by entry) = array(select entry from jsonb_array_elements({1}) as target(entry) order by entry)", field, encoded);

            return field.isNotNull().and(operator == Operator.EQUAL ? equal : equal.not());
        }

        if (property.getKeyType() != null) {
            return switch (operator) {
                case CONTAINS_KEY -> DSL.condition("exists (select 1 from jsonb_array_elements({0}) as entries(entry) where entry -> 0 = {1})", field, jsonValue(operands.getFirst()));
                case CONTAINS_VALUE -> DSL.condition("exists (select 1 from jsonb_array_elements({0}) as entries(entry) where entry -> 1 = {1})", field, jsonValue(operands.getFirst()));
                case CONTAINS_ENTRY -> jsonMember(field, Arrays.asList(operands.getFirst(), operands.getLast()));
                default -> throw new IllegalArgumentException("Unsupported JSONB map condition %s".formatted(operator));
            };
        }

        final boolean any = operator == Operator.CONTAINS_ANY;

        Condition result = any ? DSL.falseCondition() : field.isNotNull();

        for (final Object operand : operands) {
            final Condition member = jsonMember(field, operand);

            result = any ? result.or(member) : result.and(member);
        }

        return result;
    }

    private Condition jsonPathCondition(final Field<?> field, final Query.Filter<E> filter, final List<Object> operands) {
        final Operator operator = filter.condition().getOperator();

        final Field<String[]> path = DSL.val(filter.condition().getPath().toArray(String[]::new), SQLDataType.VARCHAR.getArrayDataType());

        final Field<JSONB> value = DSL.field("{0} #> cast({1} as text[])", SQLDataType.JSONB, field, path);

        final Field<JSONB> jsonNull = jsonValue(null);

        if (operator == Operator.IS_NULL || operator == Operator.IS_NOT_NULL) {
            return operator == Operator.IS_NULL ? value.eq(jsonNull) : value.ne(jsonNull);
        }

        final Class<?> type = filter.condition().getFieldType();

        final String kind = Number.class.isAssignableFrom(type) ? "number" : type == Boolean.class ? "boolean" : "string";

        final Condition expectedType = DSL.field("jsonb_typeof({0})", String.class, value).eq(kind);

        if (type == String.class) {
            final Field<String> text = DSL.field("{0} #>> cast({1} as text[])", SQLDataType.VARCHAR, field, path);

            if (operator == Operator.CONTAINS || operator == Operator.STARTS_WITH || operator == Operator.ENDS_WITH) {
                return expectedType.and(stringCondition(text, operator, String.class.cast(operands.getFirst())));
            }

            final List<Field<String>> values = operands.stream().<Field<String>>map(operand -> DSL.val(String.class.cast(operand))).toList();

            return expectedType.and(comparison(collate(text), operator, values));
        }

        return expectedType.and(comparison(value, operator, operands.stream().<Field<JSONB>>map(PostgresSchema::jsonValue).toList()));
    }

    private static Field<JSONB> jsonValue(final Object operand) {
        return DSL.val(PostgresType.encodeJson(operand), SQLDataType.JSONB);
    }

    private static Condition jsonMember(final Field<?> field, final Object operand) {
        final Field<JSONB> singleton = jsonValue(Collections.singletonList(operand));

        return DSL.condition("{0} @> {1} and exists (select 1 from jsonb_array_elements({0}) as entries(entry) where entry = {2})", field, singleton, jsonValue(operand));
    }

    private static Condition jsonSubset(final Field<?> first, final Field<?> second) {
        return DSL.condition("not exists (select 1 from jsonb_array_elements({0}) as source(entry) where not exists (select 1 from jsonb_array_elements({1}) as target(entry) where target.entry = source.entry))", first, second);
    }

    private static <Value> Field<Value> collate(final Field<Value> field) {
        return field.getType() == String.class ? DSL.field("{0} collate \"C\"", field.getDataType(), field) : field;
    }

    private static Condition stringCondition(final Field<?> field, final Operator operator, final String operand) {
        final String format = switch (operator) {
            case CONTAINS -> "strpos({0}, {1}) > 0";
            case STARTS_WITH -> "starts_with({0}, {1})";
            case ENDS_WITH -> "right({0}, char_length({1})) = {1}";
            default -> throw new IllegalArgumentException("Unsupported string condition %s".formatted(operator));
        };

        return DSL.condition(format, collate(field), DSL.val(operand));
    }

    private static <Value> Condition comparison(final Field<Value> field, final Operator operator, final List<Field<Value>> values) {
        return switch (operator) {
            case EQUAL -> field.eq(values.getFirst());
            case NOT_EQUAL -> field.ne(values.getFirst());
            case GREATER -> field.gt(values.getFirst());
            case GREATER_OR_EQUAL -> field.ge(values.getFirst());
            case LESS -> field.lt(values.getFirst());
            case LESS_OR_EQUAL -> field.le(values.getFirst());
            case BETWEEN -> field.between(values.getFirst(), values.getLast());
            case IN -> values.isEmpty() ? DSL.falseCondition() : field.in(values);
            case NOT_IN -> values.isEmpty() ? field.isNotNull() : field.notIn(values);
            default -> throw new IllegalArgumentException("Unsupported comparison %s".formatted(operator));
        };
    }

    private void validateColumnType(final DSLContext context, final Field<?> field) {
        final String expectedType = field.getDataType().getCastTypeName(context.configuration());

        final Record column = context.fetchSingle(
                """
                        SELECT pg_catalog.format_type(attribute.atttypid, NULL) AS actual_type,
                               attribute.atttypid = pg_catalog.to_regtype(?) AS matches
                        FROM pg_catalog.pg_attribute attribute
                        JOIN pg_catalog.pg_class relation ON relation.oid = attribute.attrelid
                        JOIN pg_catalog.pg_namespace namespace ON namespace.oid = relation.relnamespace
                        WHERE namespace.nspname = ?
                          AND relation.relname = ?
                          AND attribute.attname = ?
                          AND attribute.attnum > 0
                          AND NOT attribute.attisdropped
                        """, expectedType, this.schema, this.tableName, field.getName()
        );

        if (!Boolean.TRUE.equals(column.get("matches", Boolean.class))) {
            throw new IllegalStateException("Postgres column %s.%s.%s has type %s, expected %s".formatted(this.schema, this.tableName, field.getName(), column.get("actual_type", String.class), expectedType));
        }
    }

    private void validateTenantScope(final DSLContext context) {
        final boolean isolated = this.tenantScope == TenantScope.ISOLATED;

        final Record tenantColumn = context.fetchOne(
                """
                        SELECT is_nullable
                        FROM information_schema.columns
                        WHERE table_schema = ?
                          AND table_name = ?
                          AND column_name = 'tenant'
                        """, this.schema, this.tableName
        );

        if (isolated == (tenantColumn == null)) {
            throw new IllegalStateException("Tenant scope mismatch for %s.%s".formatted(this.schema, this.tableName));
        }

        if (isolated && !"NO".equals(tenantColumn.get("is_nullable", String.class))) {
            throw new IllegalStateException("Tenant column must not be nullable for %s.%s".formatted(this.schema, this.tableName));
        }

        final List<String> primaryKeys = context.fetch(
                """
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
                        """, this.schema, this.tableName
        ).getValues("column_name", String.class);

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

    private <Value> void decodeProperty(final E entity, final Property<E, Value> property, final Record record, final Field<?> field) {
        final ValueConverter<Value, ?> valueConverter = property.getValueConverter();

        if (valueConverter != null) {
            property.set(entity, this.deserialize(property, valueConverter, record, field));
            return;
        }

        property.set(entity, this.decodeValue(property, property.getValueType(), record, field));
    }

    private Object encodeValue(final Property<E, ?> property, final Field<?> field, final Object value) {
        return PostgresType.encode(property, field.getDataType(), this.toStoredValue(property, value));
    }

    private Object toStoredValue(final Property<E, ?> property, final Object value) {
        if (value == null) {
            return null;
        }

        final ValueConverter<?, ?> valueConverter = property.getValueConverter();

        if (valueConverter != null) {
            return this.serialize(valueConverter, value);
        }

        return value;
    }

    private <Value, Stored> Stored serialize(final ValueConverter<Value, Stored> valueConverter, final Object value) {
        return valueConverter.serialize(valueConverter.getValueType().cast(value));
    }

    private <Value, Stored> Value deserialize(final Property<E, Value> property, final ValueConverter<Value, Stored> valueConverter, final Record record, final Field<?> field) {
        final Stored stored = this.decodeValue(property, valueConverter.getStoredType(), record, field);
        if (stored == null) {
            return null;
        }

        return valueConverter.deserialize(stored);
    }

    private <Value> Value decodeValue(final Property<E, ?> property, final Class<Value> valueType, final Record record, final Field<?> field) {
        if (property.getElementType() != null || field.getType() == JSONB.class) {
            return valueType.cast(PostgresType.decodeTyped(property, record.get(field)));
        }

        if (PostgresType.isCollection(valueType)) {
            return PostgresType.decode(record.get(field.getQualifiedName(), byte[].class), valueType);
        }

        return record.get(field.getQualifiedName(), valueType);
    }
}