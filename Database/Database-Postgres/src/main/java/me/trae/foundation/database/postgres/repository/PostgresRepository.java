package me.trae.foundation.database.postgres.repository;

import lombok.Getter;
import me.trae.foundation.database.api.declaration.DeclarationLoader;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.entity.EntityInstantiator;
import me.trae.foundation.database.api.exception.QueryException;
import me.trae.foundation.database.api.exception.SchemaException;
import me.trae.foundation.database.api.property.Property;
import me.trae.foundation.database.api.property.PropertyRegistry;
import me.trae.foundation.database.api.query.Query;
import me.trae.foundation.database.api.repository.Repository;
import me.trae.foundation.database.api.storage.VersionedEntity;
import me.trae.foundation.database.api.write.BatchReceipt;
import me.trae.foundation.database.api.write.Write;
import me.trae.foundation.database.api.write.WriteKind;
import me.trae.foundation.database.api.write.WriteResult;
import me.trae.foundation.database.api.write.change.ChangeType;
import me.trae.foundation.database.postgres.driver.PostgresDriver;
import me.trae.foundation.database.postgres.field.PostgresFields;
import me.trae.foundation.database.postgres.index.PostgresIndexType;
import me.trae.foundation.database.postgres.query.PostgresQuery;
import me.trae.foundation.database.postgres.row.PostgresRow;
import me.trae.foundation.database.postgres.schema.SchemaDefinition;
import me.trae.foundation.database.postgres.write.CounterFolder;
import me.trae.foundation.database.postgres.write.PostgresCommitReceipt;
import me.trae.foundation.database.postgres.write.PostgresWrite;
import me.trae.foundation.database.postgres.write.WriteBatch;
import me.trae.foundation.database.postgres.write.WriteColumns;
import me.trae.foundation.database.tenant.Tenant;
import me.trae.foundation.database.tenant.TenantScope;
import org.jooq.Condition;
import org.jooq.Record;
import org.jooq.ResultQuery;
import org.jooq.SelectQuery;
import org.jooq.Table;
import org.jooq.impl.DSL;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Gatherers;

@Getter
public abstract class PostgresRepository<EntityType extends Entity> implements Repository<EntityType> {

    private static final int SNAPSHOT_SIZE = 512;

    private final CounterFolder counterFolder = new CounterFolder();

    private final Class<EntityType> entityType;
    private final String table;
    private final PostgresDriver driver;
    private final TenantScope tenantScope;
    private final List<Property<?, ?>> properties;
    private final WriteColumns columns;
    private final PostgresRow<EntityType> row;

    protected PostgresRepository(final Class<EntityType> entityType, final String table, final PostgresDriver driver, final TenantScope tenantScope, final Class<?>... declarations) {
        DeclarationLoader.load(declarations);

        this.entityType = entityType;
        this.table = table;
        this.driver = driver;
        this.tenantScope = tenantScope;
        this.properties = PropertyRegistry.getProperties(entityType);

        if (this.properties.isEmpty()) {
            throw new SchemaException("No properties registered for %s, pass the class declaring them to this repository".formatted(entityType.getName()));
        }

        this.columns = new WriteColumns(this.properties);
        this.row = new PostgresRow<>(new EntityInstantiator<>(entityType), this.properties);
    }

    public Map<Property<?, ?>, PostgresIndexType> getIndexes() {
        return Collections.emptyMap();
    }

    public List<String> getStatements() {
        final List<String> statementList = SchemaDefinition.statements(this.table, this.tenantScope.getTenant().isPresent(), this.properties, this.getIndexes());
        statementList.add(PostgresCommitReceipt.statement());

        return statementList;
    }

    @Override
    public boolean claim(final String tenant) {
        return this.driver.claim(this.table, tenant);
    }

    @Override
    public void verify() {
        this.driver.verify();
    }

    @Override
    public WriteResult apply(final Write write) {
        if (!CounterFolder.foldable(write)) {
            return PostgresWrite.apply(this.driver.getDslContext(), this.table(), this.columns, write);
        }

        return this.counterFolder.apply(write, (folded, count) -> PostgresWrite.increment(this.driver.getDslContext(), this.table(), folded, count));
    }

    @Override
    public void apply(final List<Write> writes) {
        this.apply(writes, BatchReceipt.forWrites(writes));
    }

    public void apply(final List<Write> writes, final UUID receiptId) {
        PostgresWrite.applyAll(this.driver.getDslContext(), this.table(), this.columns, writes, receiptId);
    }

    @Override
    public void applyCounterUpdates(final List<Write> writeList) {
        if (writeList.stream().anyMatch(write -> write.getKind() != WriteKind.UPDATE
                || write.getExpectedVersion() != 0L
                || write.getChanges().isEmpty()
                || write.getChanges().stream().anyMatch(change -> change.getType() != ChangeType.INCREMENT))) {
            throw new QueryException("Counter batches can only update existing rows with increments");
        }

        this.driver.getDslContext().transaction(configuration -> WriteBatch.applyCounterUpdates(DSL.using(configuration), this.table(), this.columns, writeList));
    }

    @Override
    public Optional<EntityType> findById(final UUID id) {
        final Record record = this.driver.getDslContext().select(this.row.getFields()).from(this.table()).where(PostgresQuery.conditions(Query.all(), this.tenant(), this.columns)).and(PostgresFields.ID.eq(id)).fetchOne();

        return Optional.ofNullable(record).map(this.row::map);
    }

    public Optional<VersionedEntity<EntityType>> snapshot(final UUID id) {
        return Optional.ofNullable(this.snapshotQuery(PostgresFields.ID.eq(id)).fetchOne()).map(this::snapshot);
    }

    public Map<UUID, VersionedEntity<EntityType>> snapshots(final Collection<UUID> ids) {
        final LinkedHashMap<UUID, VersionedEntity<EntityType>> snapshotMap = LinkedHashMap.newLinkedHashMap(ids.size());

        ids.stream().gather(Gatherers.windowFixed(SNAPSHOT_SIZE)).forEach(idList -> this.snapshotQuery(PostgresFields.ID.in(idList))
                .forEach(record -> snapshotMap.put(record.get(PostgresFields.ID), this.snapshot(record))));

        return snapshotMap;
    }

    @Override
    public List<EntityType> find(final Query query) {
        final SelectQuery<org.jooq.Record> select = this.driver.getDslContext().selectQuery();

        select.addSelect(this.row.getFields());
        select.addFrom(this.table());
        select.addConditions(PostgresQuery.conditions(query, this.tenant(), this.columns));
        select.addOrderBy(PostgresQuery.orders(query));

        if (query.getLimit() > 0) {
            select.addLimit(query.getLimit());
        }

        if (query.getOffset() > 0) {
            select.addOffset(query.getOffset());
        }

        return select.fetch().map(this.row::map);
    }

    @Override
    public long count(final Query query) {
        return this.driver.getDslContext().selectCount().from(this.table()).where(PostgresQuery.conditions(query, this.tenant(), this.columns)).fetchOne(0, long.class);
    }

    private String tenant() {
        return this.tenantScope.getTenant().map(Tenant::getName).orElse(null);
    }

    private ResultQuery<Record> snapshotQuery(final Condition condition) {
        return this.driver.getDslContext().select(this.row.getFields()).select(PostgresFields.VERSION).from(this.table()).where(PostgresQuery.conditions(Query.all(), this.tenant(), this.columns)).and(condition);
    }

    private VersionedEntity<EntityType> snapshot(final Record record) {
        return new VersionedEntity<>(this.row.map(record), record.get(PostgresFields.VERSION));
    }

    private Table<?> table() {
        return DSL.table(DSL.name(this.table));
    }
}
