package me.trae.foundation.database.core.registry;

import lombok.Getter;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.exception.SchemaException;
import me.trae.foundation.database.api.repository.Repository;
import me.trae.foundation.database.api.write.Write;
import me.trae.foundation.database.holder.entity.EntityHolder;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

@Getter
public final class EntityRegistry {

    private final ConcurrentHashMap<Class<?>, Repository<?>> repositoryMap = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Class<?>, EntityHolder<?, ?>> holderMap = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Repository<?>> tableMap = new ConcurrentHashMap<>();

    public synchronized void register(final Repository<?> repository, final EntityHolder<?, ?> holder) {
        final Repository<?> registered = this.tableMap.get(repository.getTable());
        if (registered != null) {
            final EntityHolder<?, ?> registeredHolder = this.holderMap.get(registered.getEntityType());
            if (holder.hasBufferedCounters() || registeredHolder.hasBufferedCounters()) {
                throw new SchemaException("Buffered counters on %s require a dedicated holder and table".formatted(repository.getTable()));
            }
        }

        this.repositoryMap.put(repository.getEntityType(), repository);

        this.holderMap.put(repository.getEntityType(), holder);

        this.tableMap.put(repository.getTable(), repository);
    }

    public void apply(final Write write) {
        this.repository(write.getKey().getTable()).apply(write);
    }

    public void apply(final List<Write> writes) {
        final LinkedHashMap<String, List<Write>> tableWrites = new LinkedHashMap<>();

        writes.forEach(write -> tableWrites.computeIfAbsent(write.getKey().getTable(), _ -> new ArrayList<>()).add(write));

        tableWrites.keySet().forEach(this::repository);

        tableWrites.forEach(this::apply);
    }

    @SuppressWarnings("unchecked")
    public <EntityType extends Entity> Repository<EntityType> getRepository(final Class<EntityType> entityType) {
        return (Repository<EntityType>) this.repositoryMap.get(entityType);
    }

    @SuppressWarnings("unchecked")
    public <EntityType extends Entity> EntityHolder<EntityType, ?> getHolder(final Class<EntityType> entityType) {
        return (EntityHolder<EntityType, ?>) this.holderMap.get(entityType);
    }

    public Collection<EntityHolder<?, ?>> getHolders() {
        return this.holderMap.values();
    }

    private void apply(final String table, final List<Write> writes) {
        this.repository(table).apply(writes);
    }

    private Repository<?> repository(final String table) {
        final Repository<?> repository = this.tableMap.get(table);

        if (repository == null) {
            throw new SchemaException("No repository is registered for table %s, construct it before the database starts".formatted(table));
        }

        return repository;
    }
}