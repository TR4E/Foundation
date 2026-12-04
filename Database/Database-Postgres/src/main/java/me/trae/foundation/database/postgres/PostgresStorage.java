package me.trae.foundation.database.postgres;

import lombok.Getter;
import me.trae.foundation.database.api.storage.Storage;
import org.jooq.Condition;
import org.jooq.Field;
import org.jooq.Query;
import org.jooq.Record;
import org.jooq.impl.DSL;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

public final class PostgresStorage<Key, Value> implements Storage<Key, Value> {

    private final PostgresDriver postgresDriver;

    private final PostgresSchema<Key, Value> schema;
    private final TenantScope tenantScope;
    private final String tenant;
    private final Set<Field<?>> writableFieldSet;

    @Getter
    private final String namespace;

    public PostgresStorage(final PostgresDriver postgresDriver, final PostgresSchema<Key, Value> schema, final TenantScope tenantScope, final String tenant, final String namespace) {
        this.postgresDriver = postgresDriver;
        this.schema = schema;
        this.tenantScope = tenantScope;
        this.tenant = tenant;
        this.namespace = namespace;

        final Set<Field<?>> writableFieldSet = new HashSet<>(schema.getFields());

        writableFieldSet.remove(schema.getKeyField());
        writableFieldSet.remove(schema.getTenantField());

        this.writableFieldSet = Set.copyOf(writableFieldSet);
    }

    @Override
    public void save(final Key key, final Value value) {
        this.insertQuery(key, value).execute();
    }

    @Override
    public void saveAll(final Map<Key, Value> map) {
        if (map.isEmpty()) {
            return;
        }

        final List<Query> queryList = new ArrayList<>(map.size());

        map.forEach((key, value) -> queryList.add(this.insertQuery(key, value)));

        this.postgresDriver.getContext().batch(queryList).execute();
    }

    @Override
    public void delete(final Key key) {
        this.postgresDriver.getContext().deleteFrom(this.schema.getTable()).where(this.condition(key)).execute();
    }

    @Override
    public void deleteAll(final Collection<Key> keys) {
        if (keys.isEmpty()) {
            return;
        }

        this.postgresDriver.getContext().deleteFrom(this.schema.getTable()).where(this.condition(keys)).execute();
    }

    @Override
    public Optional<Value> get(final Key key) {
        final Record record = this.postgresDriver.getContext()
                .select(this.schema.getFields())
                .from(this.schema.getTable())
                .where(this.condition(key))
                .fetchOne();

        if (record == null) {
            return Optional.empty();
        }

        return Optional.of(this.schema.decode(record));
    }

    @Override
    public Map<Key, Value> getAll(final Collection<Key> keys) {
        if (keys.isEmpty()) {
            return Collections.emptyMap();
        }

        final Map<Key, Value> entryMap = new HashMap<>(keys.size());

        for (final Record record : this.postgresDriver.getContext()
                .select(this.schema.getFields())
                .from(this.schema.getTable())
                .where(this.condition(keys))
                .fetch()) {
            entryMap.put(record.get(this.schema.getKeyField()), this.schema.decode(record));
        }

        return entryMap;
    }

    @Override
    public boolean contains(final Key key) {
        return this.postgresDriver.getContext().fetchExists(this.postgresDriver.getContext()
                .selectOne()
                .from(this.schema.getTable())
                .where(this.condition(key)));
    }

    @Override
    public long size() {
        final Long size = this.postgresDriver.getContext()
                .select(DSL.count().cast(Long.class))
                .from(this.schema.getTable())
                .where(this.tenantCondition())
                .fetchSingle()
                .value1();

        return size;
    }

    public boolean update(final Key key, final Field<Long> revisionField, final long expectedRevision, final Map<Field<?>, Object> changes) {
        if (changes.isEmpty()) {
            return false;
        }

        this.validateFields(changes);

        if (changes.containsKey(revisionField)) {
            throw new IllegalArgumentException("Revision cannot be modified directly");
        }

        return this.postgresDriver.getContext()
                .update(this.schema.getTable())
                .set(changes)
                .set(revisionField, revisionField.plus(1L))
                .where(this.condition(key).and(revisionField.eq(expectedRevision)))
                .execute() == 1;
    }

    public boolean update(final Key key, final Map<Field<?>, Object> changes) {
        if (changes.isEmpty()) {
            return false;
        }

        this.validateFields(changes);

        return this.postgresDriver.getContext()
                .update(this.schema.getTable())
                .set(changes)
                .where(this.condition(key))
                .execute() == 1;
    }

    public boolean delete(final Key key, final Field<Long> revisionField, final long expectedRevision) {
        return this.postgresDriver.getContext()
                .deleteFrom(this.schema.getTable())
                .where(this.condition(key).and(revisionField.eq(expectedRevision)))
                .execute() == 1;
    }

    public <PropertyValue> Optional<Value> findBy(final Field<PropertyValue> field, final PropertyValue value) {
        final Record record = this.postgresDriver.getContext()
                .select(this.schema.getFields())
                .from(this.schema.getTable())
                .where(this.tenantCondition().and(field.eq(value)))
                .fetchOne();

        if (record == null) {
            return Optional.empty();
        }

        return Optional.of(this.schema.decode(record));
    }

    public <PropertyValue> List<Value> findAllBy(final Field<PropertyValue> field, final PropertyValue value, final int limit) {
        if (limit <= 0) {
            throw new IllegalArgumentException("Limit must be positive");
        }

        return this.postgresDriver.getContext()
                .select(this.schema.getFields())
                .from(this.schema.getTable())
                .where(this.tenantCondition().and(field.eq(value)))
                .limit(limit)
                .fetch(this.schema::decode);
    }

    private Query insertQuery(final Key key, final Value value) {
        final Map<Field<?>, Object> valueMap = this.schema.encode(value);

        this.validateFields(valueMap);

        final Map<Field<?>, Object> fieldMap = new HashMap<>(valueMap);

        fieldMap.put(this.schema.getKeyField(), key);

        if (this.tenantScope == TenantScope.ISOLATED) {
            fieldMap.put(this.schema.getTenantField(), this.tenant);
        }

        return this.postgresDriver.getContext().insertInto(this.schema.getTable()).set(fieldMap);
    }

    private Condition condition(final Key key) {
        return this.schema.getKeyField().eq(key).and(this.tenantCondition());
    }

    private Condition condition(final Collection<Key> keys) {
        return this.schema.getKeyField().in(keys).and(this.tenantCondition());
    }

    private Condition tenantCondition() {
        if (this.tenantScope == TenantScope.ISOLATED) {
            return this.schema.getTenantField().eq(this.tenant);
        }

        return DSL.noCondition();
    }

    private void validateFields(final Map<Field<?>, Object> fieldMap) {
        for (final Field<?> field : fieldMap.keySet()) {
            if (!this.writableFieldSet.contains(field)) {
                throw new IllegalArgumentException("Invalid writable field: %s".formatted(field.getName()));
            }
        }
    }
}