package me.trae.foundation.database.api.property;

import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Getter;
import me.trae.foundation.database.api.converter.ValueConverter;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.index.IndexType;

import java.util.Collection;
import java.util.List;
import java.util.Map;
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
    private final ValueConverter<Value, ?> valueConverter;
    private final Class<?> elementType, keyType, mapValueType;

    public static <E extends Entity, Value> Property<E, Value> create(final Class<E> entityType, final Class<Value> valueType, final String fieldName, final Function<E, Value> getter, final BiConsumer<E, Value> setter, final Set<PropertyTag> tags, final IndexType indexType, final ValueConverter<Value, ?> valueConverter) {
        return new Property<>(entityType, valueType, fieldName, getter, setter, Set.copyOf(tags), indexType, valueConverter, null, null, null);
    }

    public static <E extends Entity, Value> Property<E, Value> create(final Class<E> entityType, final Class<Value> valueType, final String fieldName, final Function<E, Value> getter, final BiConsumer<E, Value> setter, final Set<PropertyTag> tags, final IndexType indexType) {
        return create(entityType, valueType, fieldName, getter, setter, Set.copyOf(tags), indexType, null);
    }

    public static <E extends Entity, Value> Property<E, Value> create(final Class<E> entityType, final Class<Value> valueType, final String fieldName, final Function<E, Value> getter, final BiConsumer<E, Value> setter, final Set<PropertyTag> tags) {
        return create(entityType, valueType, fieldName, getter, setter, Set.copyOf(tags), null, null);
    }

    public static <E extends Entity, Value> Property<E, Value> create(final Class<E> entityType, final Class<Value> valueType, final String fieldName, final Function<E, Value> getter, final BiConsumer<E, Value> setter, final Set<PropertyTag> tags, final ValueConverter<Value, ?> valueConverter) {
        return create(entityType, valueType, fieldName, getter, setter, Set.copyOf(tags), null, valueConverter);
    }

    public static <E extends Entity, Element> Property<E, List<Element>> createList(final Class<E> entityType, final Class<Element> elementType, final String fieldName, final Function<E, List<Element>> getter, final BiConsumer<E, List<Element>> setter, final Set<PropertyTag> tags) {
        validateComponentType(elementType);

        return new Property<>(entityType, collectionType(List.class), fieldName, getter, setter, Set.copyOf(tags), null, null, elementType, null, null);
    }

    public static <E extends Entity, Element> Property<E, Set<Element>> createSet(final Class<E> entityType, final Class<Element> elementType, final String fieldName, final Function<E, Set<Element>> getter, final BiConsumer<E, Set<Element>> setter, final Set<PropertyTag> tags) {
        validateComponentType(elementType);

        return new Property<>(entityType, collectionType(Set.class), fieldName, getter, setter, Set.copyOf(tags), null, null, elementType, null, null);
    }

    public static <E extends Entity, Key, Value> Property<E, Map<Key, Value>> createMap(final Class<E> entityType, final Class<Key> mapKeyType, final Class<Value> mapValueType, final String fieldName, final Function<E, Map<Key, Value>> getter, final BiConsumer<E, Map<Key, Value>> setter, final Set<PropertyTag> tags) {
        validateComponentType(mapKeyType);
        validateComponentType(mapValueType);

        return new Property<>(entityType, collectionType(Map.class), fieldName, getter, setter, Set.copyOf(tags), null, null, null, mapKeyType, mapValueType);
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

    public Class<?> getStoredType() {
        if (this.valueConverter != null) {
            return this.valueConverter.getStoredType();
        }

        return this.valueType;
    }

    @SuppressWarnings("unchecked")
    private static <Value> Class<Value> collectionType(final Class<?> type) {
        return (Class<Value>) type;
    }

    private static void validateComponentType(final Class<?> type) {
        if (type == null) {
            throw new IllegalArgumentException("A collection component type is required");
        }

        if (type == Object.class || type == Void.class || type.isPrimitive() || Collection.class.isAssignableFrom(type) || Map.class.isAssignableFrom(type)) {
            throw new IllegalArgumentException("Unsupported collection component type %s".formatted(type.getTypeName()));
        }
    }
}