package me.trae.foundation.database.postgres.storage;

import lombok.AllArgsConstructor;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.query.Query;
import me.trae.foundation.database.api.storage.PersistentStorage;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.postgres.driver.PostgresDriver;
import me.trae.foundation.database.postgres.schema.PostgresSchema;
import me.trae.foundation.database.postgres.type.PostgresType;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.JSONB;
import org.jooq.Record;
import org.jooq.SelectLimitStep;
import org.jooq.SortField;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

@AllArgsConstructor
public final class PostgresStorage<E extends Entity> implements PersistentStorage<E> {

    private final ThreadLocal<DSLContext> lockedContext = new ThreadLocal<>();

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

        final List<org.jooq.Query> queryList = new ArrayList<>(map.size());

        map.forEach((id, entity) -> queryList.add(this.insertQuery(id, entity)));

        this.getContext().transaction(configuration -> {
            DSL.using(configuration).batch(queryList).execute();
        });
    }

    @Override
    public void delete(final UUID id) {
        this.getContext()
                .deleteFrom(this.schema.getTable())
                .where(this.condition(id))
                .execute();
    }

    @Override
    public void deleteAll(final Collection<UUID> keys) {
        if (keys.isEmpty()) {
            return;
        }

        this.getContext()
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
        final Record record = this.getContext()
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

        for (final Record record : this.getContext()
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
        return this.getContext()
                .fetchExists(this.getContext()
                        .selectOne()
                        .from(this.schema.getTable())
                        .where(this.condition(id)));
    }

    @Override
    public long size() {
        return this.getContext()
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

        return this.getContext()
                .update(this.schema.getTable())
                .set(values)
                .set(this.schema.getRevisionField(), this.schema.getRevisionField().plus(1L))
                .where(this.condition(id).and(this.schema.getRevisionField().eq(expectedRevision)))
                .execute() == 1;
    }

    @Override
    public boolean delete(final UUID id, final long expectedRevision) {
        return this.getContext()
                .deleteFrom(this.schema.getTable())
                .where(this.condition(id).and(this.schema.getRevisionField().eq(expectedRevision)))
                .execute() == 1;
    }

    @Override
    public <Value> Value execute(final UUID id, final Supplier<Value> supplier) {
        if (this.lockedContext.get() != null) {
            throw new IllegalStateException("Nested Postgres storage operation");
        }

        final String tenant = this.schema.getTenantScope() == TenantScope.ISOLATED ? this.tenant : "";

        final String key = "%s:%s:%s:%s".formatted(this.schema.getSchema(), this.schema.getTableName(), tenant, id);

        final DSLContext context = this.postgresDriver.getContext();

        for (int attempt = 0; ; attempt++) {
            final AtomicBoolean supplierStarted = new AtomicBoolean();

            try {
                return context.connectionResult(connection -> {
                    final DSLContext lockedContext = DSL.using(connection, context.dialect(), context.settings());

                    try {
                        lockedContext.execute("SELECT pg_advisory_lock(hashtextextended(?, 0))", key);
                    } catch (final RuntimeException exception) {
                        this.postgresDriver.evictConnection(connection);
                        throw exception;
                    }

                    this.lockedContext.set(lockedContext);

                    final Value value;

                    try {
                        supplierStarted.set(true);

                        value = supplier.get();
                    } catch (final RuntimeException | Error exception) {
                        try {
                            this.releaseLock(connection, lockedContext, key);
                        } catch (final RuntimeException suppressed) {
                            exception.addSuppressed(suppressed);
                        }

                        throw exception;
                    } finally {
                        this.lockedContext.remove();
                    }

                    this.releaseLock(connection, lockedContext, key);

                    return value;
                });
            } catch (final DataAccessException exception) {
                final String state = exception.sqlState();

                if (attempt != 0 || supplierStarted.get() || !state.startsWith("08")) {
                    throw exception;
                }
            }
        }
    }

    @Override
    public Optional<E> findBy(final String property, final Object value) {
        final Field<?> field = this.legacyQueryField(property);
        final Object encoded = this.schema.encodeValue(property, value);

        final Record record = this.getContext().select(this.schema.getFields()).from(this.schema.getTable()).where(this.tenantCondition().and(this.propertyCondition(field, encoded))).orderBy(this.schema.getKeyField()).limit(1).fetchOne();

        if (record == null) {
            return Optional.empty();
        }

        return Optional.of(this.schema.decode(record));
    }

    @Override
    public List<E> findAllBy(final String property, final Object value) {
        final Field<?> field = this.legacyQueryField(property);
        final Object encoded = this.schema.encodeValue(property, value);

        return this.getContext().select(this.schema.getFields()).from(this.schema.getTable()).where(this.tenantCondition().and(this.propertyCondition(field, encoded))).orderBy(this.schema.getKeyField()).fetch(this.schema::decode);
    }

    @Override
    public List<E> findAllByQuery(final Query<E> query) {
        if (query == null || query.getEntityType() != this.schema.getEntityType()) {
            throw new IllegalArgumentException("Invalid query for %s".formatted(this.schema.getEntityType().getSimpleName()));
        }

        final Condition condition = query.combine(this.schema::condition, Condition::and, Condition::or, DSL.noCondition());

        final List<SortField<?>> order = new ArrayList<>();

        query.getOrders().forEach(sort -> order.add(this.schema.sort(sort)));

        order.add(this.schema.getKeyField().asc());

        final SelectLimitStep<Record> selection = this.getContext().select(this.schema.getFields()).from(this.schema.getTable()).where(this.tenantCondition().and(condition)).orderBy(order);

        return query.getLimit() == 0 ? selection.fetch(this.schema::decode) : selection.limit(query.getLimit()).fetch(this.schema::decode);
    }

    @Override
    public boolean supportsExactLookup(final String property) {
        final Field<?> field = this.schema.getPropertyFieldMap().get(property);

        return field != null && field.getType() != JSONB.class && !PostgresType.isCollection(this.schema.getPropertyMap().get(property).getStoredType());
    }

    public Optional<Long> getRevision(final UUID id) {
        return this.getContext()
                .select(this.schema.getRevisionField())
                .from(this.schema.getTable())
                .where(this.condition(id))
                .fetchOptional(this.schema.getRevisionField());
    }

    private Field<?> legacyQueryField(final String name) {
        final Field<?> field = this.schema.getPropertyFieldMap().get(name);
        if (field == null) {
            throw new IllegalArgumentException("Unknown persistent property %s".formatted(name));
        }

        if (PostgresType.isCollection(this.schema.getPropertyMap().get(name).getStoredType())) {
            throw new IllegalArgumentException("Collection property lookups are not supported by Postgres");
        }

        if (field.getType() == JSONB.class) {
            throw new IllegalArgumentException("Use a condition to search JSONB property %s".formatted(name));
        }

        return field;
    }

    private void releaseLock(final Connection connection, final DSLContext context, final String key) {
        try {
            final Boolean released = context.fetchSingle("SELECT pg_advisory_unlock(hashtextextended(?, 0))", key).get(0, Boolean.class);

            if (!Boolean.TRUE.equals(released)) {
                throw new IllegalStateException("Failed to release Postgres advisory lock");
            }
        } catch (final RuntimeException exception) {
            this.postgresDriver.evictConnection(connection);

            throw exception;
        }
    }

    private DSLContext getContext() {
        final DSLContext context = this.lockedContext.get();

        return context != null ? context : this.postgresDriver.getContext();
    }

    private org.jooq.Query insertQuery(final UUID id, final E entity) {
        if (!id.equals(entity.getId())) {
            throw new IllegalArgumentException("Entity ID does not match storage key");
        }

        final Map<Field<?>, Object> values = this.schema.encode(entity);

        values.put(this.schema.getKeyField(), id);

        if (this.schema.getTenantScope() == TenantScope.ISOLATED) {
            values.put(this.schema.getTenantField(), this.tenant);
        }

        return this.getContext()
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