package me.trae.foundation.database.api.property;

import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Getter;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.index.IndexType;

import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Function;

@AllArgsConstructor(access = AccessLevel.PRIVATE)
@Getter
public final class Property<E extends Entity, Value> {

    private final Class<E> entityType;
    private final Class<Value> valueType;
    private final String fieldName;
    private final Function<E, Value> getter;
    private final BiConsumer<E, Value> setter;
    private final Set<PropertyTag> tags;
    private final IndexType indexType;

    public static <E extends Entity, Value> Property<E, Value> create(final Class<E> entityType, final Class<Value> valueType, final String fieldName, final Function<E, Value> getter, final BiConsumer<E, Value> setter, final Set<PropertyTag> tags, final IndexType indexType) {
        return new Property<>(entityType, valueType, fieldName, getter, setter, Set.copyOf(tags), indexType);
    }

    public static <E extends Entity, Value> Property<E, Value> create(final Class<E> entityType, final Class<Value> valueType, final String fieldName, final Function<E, Value> getter, final BiConsumer<E, Value> setter, final Set<PropertyTag> tags) {
        return new Property<>(entityType, valueType, fieldName, getter, setter, Set.copyOf(tags), null);
    }

    public Value get(final E entity) {
        return this.getter.apply(entity);
    }

    public void set(final E entity, final Value value) {
        this.setter.accept(entity, value);
    }

    public boolean hasTag(final PropertyTag tag) {
        return this.tags.contains(tag);
    }
}