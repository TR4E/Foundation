package me.trae.foundation.database.postgres.storage;

import lombok.AllArgsConstructor;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.storage.PersistentStorage;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.postgres.driver.PostgresDriver;
import me.trae.foundation.database.postgres.schema.PostgresSchema;
import me.trae.foundation.database.postgres.type.PostgresType;
import org.jooq.Condition;
import org.jooq.Field;
import org.jooq.Query;
import org.jooq.Record;
import org.jooq.impl.DSL;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@AllArgsConstructor
public final class PostgresStorage<E extends Entity> implements PersistentStorage<E> {

    private final PostgresDriver postgresDriver;

    private final PostgresSchema<E> schema;
    private final String tenant;

    @Override
    public String getNamespace() {
        return this.schema.getTableName();
    }

    @Override
    public void save(final UUID id, final E entity) {
        this.insertQuery(id, entity).execute();
    }

    @Override
    public void saveAll(final Map<UUID, E> map) {
        if (map.isEmpty()) {
            return;
        }

        final List<Query> queryList = new ArrayList<>(map.size());

        map.forEach((id, entity) -> queryList.add(this.insertQuery(id, entity)));

        this.postgresDriver.getContext().transaction(configuration -> {
            DSL.using(configuration).batch(queryList).execute();
        });
    }

    @Override
    public void delete(final UUID id) {
        this.postgresDriver.getContext()
                .deleteFrom(this.schema.getTable())
                .where(this.condition(id))
                .execute();
    }

    @Override
    public void deleteAll(final Collection<UUID> keys) {
        if (keys.isEmpty()) {
            return;
        }

        this.postgresDriver.getContext()
                .deleteFrom(this.schema.getTable())
                .where(this.condition(keys))
                .execute();
    }

    @Override
    public Optional<E> get(final UUID id) {
        return this.getSnapshot(id).map(Snapshot::entity);
    }

    @Override
    public Optional<Snapshot<E>> getSnapshot(final UUID id) {
        final Record record = this.postgresDriver.getContext()
                .select(this.schema.getFields())
                .from(this.schema.getTable())
                .where(this.condition(id))
                .fetchOne();

        if (record == null) {
            return Optional.empty();
        }

        return Optional.of(new Snapshot<>(this.schema.decode(record), record.get(this.schema.getRevisionField())));
    }

    @Override
    public Map<UUID, E> getAll(final Collection<UUID> keys) {
        if (keys.isEmpty()) {
            return Collections.emptyMap();
        }

        final Map<UUID, E> entityMap = new HashMap<>(keys.size());

        for (final Record record : this.postgresDriver.getContext()
                .select(this.schema.getFields())
                .from(this.schema.getTable())
                .where(this.condition(keys))
                .fetch()) {
            final E entity = this.schema.decode(record);

            entityMap.put(entity.getId(), entity);
        }

        return entityMap;
    }

    @Override
    public boolean contains(final UUID id) {
        return this.postgresDriver.getContext()
                .fetchExists(this.postgresDriver.getContext()
                        .selectOne()
                        .from(this.schema.getTable())
                        .where(this.condition(id)));
    }

    @Override
    public long size() {
        return this.postgresDriver.getContext()
                .select(DSL.count().cast(Long.class))
                .from(this.schema.getTable())
                .where(this.tenantCondition())
                .fetchSingle()
                .value1();
    }

    @Override
    public boolean update(final UUID id, final long expectedRevision, final Map<String, Object> changes) {
        final Map<Field<?>, Object> values = this.schema.encodeChanges(changes);

        if (values.isEmpty()) {
            return false;
        }

        return this.postgresDriver.getContext()
                .update(this.schema.getTable())
                .set(values)
                .set(this.schema.getRevisionField(), this.schema.getRevisionField().plus(1L))
                .where(this.condition(id).and(this.schema.getRevisionField().eq(expectedRevision)))
                .execute() == 1;
    }

    @Override
    public boolean delete(final UUID id, final long expectedRevision) {
        return this.postgresDriver.getContext()
                .deleteFrom(this.schema.getTable())
                .where(this.condition(id).and(this.schema.getRevisionField().eq(expectedRevision)))
                .execute() == 1;
    }

    public Optional<Long> getRevision(final UUID id) {
        return this.postgresDriver.getContext()
                .select(this.schema.getRevisionField())
                .from(this.schema.getTable())
                .where(this.condition(id))
                .fetchOptional(this.schema.getRevisionField());
    }

    @Override
    public Optional<E> findBy(final String property, final Object value) {
        final Field<?> field = this.schema.getPropertyFields().get(property);
        if (field == null) {
            throw new IllegalArgumentException("Unknown persistent property %s".formatted(property));
        }

        if (value != null && PostgresType.isCollection(value.getClass())) {
            throw new IllegalArgumentException("Collection property lookups are not supported by Postgres");
        }

        final Object encoded = PostgresType.encode(value);

        final Record record = this.postgresDriver.getContext()
                .select(this.schema.getFields())
                .from(this.schema.getTable())
                .where(this.tenantCondition().and(this.propertyCondition(field, encoded)))
                .orderBy(this.schema.getKeyField())
                .limit(1)
                .fetchOne();

        if (record == null) {
            return Optional.empty();
        }

        return Optional.of(this.schema.decode(record));
    }

    private Query insertQuery(final UUID id, final E entity) {
        if (!id.equals(entity.getId())) {
            throw new IllegalArgumentException("Entity ID does not match storage key");
        }

        final Map<Field<?>, Object> values = this.schema.encode(entity);

        values.put(this.schema.getKeyField(), id);

        if (this.schema.getTenantScope() == TenantScope.ISOLATED) {
            values.put(this.schema.getTenantField(), this.tenant);
        }

        return this.postgresDriver.getContext()
                .insertInto(this.schema.getTable())
                .set(values);
    }

    private <Value> Condition propertyCondition(final Field<Value> field, final Object value) {
        if (value == null) {
            return field.isNull();
        }

        return field.eq(DSL.val(value, field.getDataType()));
    }

    private Condition condition(final UUID id) {
        return this.schema.getKeyField().eq(id).and(this.tenantCondition());
    }

    private Condition condition(final Collection<UUID> keys) {
        return this.schema.getKeyField().in(keys).and(this.tenantCondition());
    }

    private Condition tenantCondition() {
        if (this.schema.getTenantScope() == TenantScope.ISOLATED) {
            return this.schema.getTenantField().eq(this.tenant);
        }

        return DSL.noCondition();
    }
}