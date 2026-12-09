package me.trae.foundation.database.engine.registry;

import lombok.AccessLevel;
import lombok.Getter;
import me.trae.foundation.database.api.codec.JsonCodec;
import me.trae.foundation.database.api.converter.ValueConverter;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.property.Property;
import me.trae.foundation.database.api.property.PropertyTag;

import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

@Getter
public final class PropertyRegistry<E extends Entity> {

    private final Map<String, Property<E, ?>> propertyMap;
    private final Map<Property<E, ?>, String> nameMap;

    private final Map<String, Property<E, ?>> indexedPropertyMap, persistentPropertyMap;

    @Getter(AccessLevel.NONE)
    private final List<Property<E, ?>> memoryPropertyList;

    private final Constructor<E> constructor;

    @SuppressWarnings("unchecked")
    public PropertyRegistry(final Class<E> entityType, final Class<?> propertyType) {
        final Map<String, Property<E, ?>> properties = new HashMap<>();

        final Map<Property<E, ?>, String> names = new HashMap<>();

        final Map<String, Property<E, ?>> indexedProperties = new HashMap<>();

        final Map<String, Property<E, ?>> persistentProperties = new HashMap<>();

        final List<Property<E, ?>> memoryProperties = new ArrayList<>();

        for (final Field field : propertyType.getDeclaredFields()) {
            if (!Modifier.isStatic(field.getModifiers()) || !Property.class.isAssignableFrom(field.getType())) {
                continue;
            }

            try {
                final Property<E, ?> property = (Property<E, ?>) field.get(null);

                final String name = property == null ? null : property.getFieldName();

                if (property == null || name == null || name.isBlank() || property.getEntityType() != entityType) {
                    throw new IllegalArgumentException("Invalid property %s for %s".formatted(name, entityType.getSimpleName()));
                }

                if (properties.putIfAbsent(name, property) != null || names.putIfAbsent(property, name) != null) {
                    throw new IllegalStateException("Duplicate property %s".formatted(name));
                }

                if (property.hasTag(PropertyTag.INDEX_GROUP) && property.hasTag(PropertyTag.INDEX_UNIQUE)) {
                    throw new IllegalArgumentException("Property %s cannot have multiple index tags".formatted(name));
                }

                if (property.hasTag(PropertyTag.INDEX_GROUP) || property.hasTag(PropertyTag.INDEX_UNIQUE)) {
                    final Class<?> valueType = property.getValueType();

                    if (List.class.isAssignableFrom(valueType) || Set.class.isAssignableFrom(valueType) || Map.class.isAssignableFrom(valueType)) {
                        throw new IllegalArgumentException("Collection property %s cannot have a cache index".formatted(name));
                    }

                    indexedProperties.put(name, property);
                }

                if (property.hasTag(PropertyTag.MEMORY)) {
                    memoryProperties.add(property);
                } else {
                    persistentProperties.put(name, property);
                }
            } catch (final IllegalAccessException exception) {
                throw new IllegalStateException("Failed to register property %s".formatted(field.getName()), exception);
            }
        }

        this.propertyMap = Map.copyOf(properties);
        this.nameMap = Map.copyOf(names);
        this.indexedPropertyMap = Map.copyOf(indexedProperties);
        this.persistentPropertyMap = Map.copyOf(persistentProperties);
        this.memoryPropertyList = List.copyOf(memoryProperties);

        try {
            this.constructor = entityType.getDeclaredConstructor(UUID.class);

            this.constructor.setAccessible(true);
        } catch (final ReflectiveOperationException exception) {
            throw new IllegalStateException("Failed to resolve constructor for %s".formatted(entityType.getSimpleName()), exception);
        }
    }

    public String getName(final Property<E, ?> property) {
        final String name = this.nameMap.get(property);
        if (name == null) {
            throw new IllegalArgumentException("Property is not registered");
        }

        return name;
    }

    public Property<E, ?> getProperty(final String name) {
        final Property<E, ?> property = this.propertyMap.get(name);
        if (property == null) {
            throw new IllegalArgumentException("Property %s is not registered".formatted(name));
        }

        return property;
    }

    public Map<String, Object> encode(final E entity, final boolean persistentOnly) {
        final Map<String, Object> values = new HashMap<>();

        final Map<String, Property<E, ?>> properties = persistentOnly ? this.persistentPropertyMap : this.propertyMap;

        properties.forEach((name, property) -> values.put(name, property.get(entity)));

        return values;
    }

    public Map<String, Object> changes(final E previous, final E updated, final boolean persistentOnly) {
        final Map<String, Object> changes = new HashMap<>();

        final Map<String, Property<E, ?>> properties = persistentOnly ? this.persistentPropertyMap : this.propertyMap;

        properties.forEach((name, property) -> {
            final Object oldValue = property.get(previous);
            final Object newValue = property.get(updated);

            if (this.matchesValue(property, oldValue, newValue)) {
                return;
            }

            changes.put(name, newValue);
        });

        return changes;
    }

    public boolean contains(final Property<E, ?> property) {
        return this.nameMap.containsKey(property);
    }

    public void apply(final E entity, final Map<String, Object> values) {
        values.forEach((name, value) -> this.apply(entity, this.getProperty(name), value));
    }

    public void applyMemory(final E source, final E target) {
        this.memoryPropertyList.forEach(property -> this.apply(target, property, property.get(source)));
    }

    public E copy(final E entity, final boolean copyPersistentValues) {
        try {
            final E copy = this.constructor.newInstance(entity.getId());

            for (final Property<E, ?> property : this.propertyMap.values()) {
                this.copyProperty(entity, copy, property, copyPersistentValues);
            }

            return copy;
        } catch (final ReflectiveOperationException exception) {
            throw new IllegalStateException("Failed to copy entity", exception);
        }
    }

    public E copy(final E entity) {
        return this.copy(entity, true);
    }

    private <Value> void copyProperty(final E source, final E target, final Property<E, Value> property, final boolean copyPersistentValues) {
        final Value value = property.get(source);

        if (!copyPersistentValues && !property.hasTag(PropertyTag.MEMORY)) {
            property.set(target, value);
            return;
        }

        if (value != null && property.getValueConverter() != null) {
            property.set(target, this.copyConvertedValue(property.getValueConverter(), value));

            return;
        }

        property.set(target, this.copyValue(value));
    }

    private <Value, Stored> Value copyConvertedValue(final ValueConverter<Value, Stored> converter, final Value value) {
        return converter.deserialize(converter.serialize(value));
    }

    @SuppressWarnings("unchecked")
    private <Value> Value copyValue(final Value value) {
        if (value == null) {
            return null;
        }

        switch (value) {
            case final List<?> list -> {
                final List<Object> copy = new ArrayList<>(list.size());

                list.forEach(element -> copy.add(this.copyValue(element)));

                return (Value) copy;
            }

            case final Set<?> set -> {
                final LinkedHashSet<Object> copy = new LinkedHashSet<>();

                set.forEach(element -> copy.add(this.copyValue(element)));

                return (Value) copy;
            }

            case final Map<?, ?> map -> {
                final LinkedHashMap<Object, Object> copy = new LinkedHashMap<>();

                map.forEach((key, element) -> copy.put(this.copyValue(key), this.copyValue(element)));

                return (Value) copy;
            }

            default -> {}
        }

        if (value.getClass().isArray()) {
            final int length = Array.getLength(value);

            final Object copy = Array.newInstance(value.getClass().getComponentType(), length);

            for (int index = 0; index < length; index++) {
                Array.set(copy, index, this.copyValue(Array.get(value, index)));
            }

            return (Value) copy;
        }

        if (isImmutable(value)) {
            return value;
        }

        return JsonCodec.copy(value, (Class<Value>) value.getClass());
    }

    @SuppressWarnings("unchecked")
    private <Value> void apply(final E entity, final Property<E, Value> property, final Object value) {
        property.set(entity, (Value) value);
    }

    private boolean deepEquals(final Object first, final Object second) {
        if (first == second) {
            return true;
        }

        if (first == null || second == null) {
            return false;
        }

        switch (first) {
            case final List<?> firstList when second instanceof final List<?> secondList -> {
                if (firstList.size() != secondList.size()) {
                    return false;
                }

                final Iterator<?> firstIterator = firstList.iterator();
                final Iterator<?> secondIterator = secondList.iterator();

                while (firstIterator.hasNext()) {
                    if (!this.deepEquals(firstIterator.next(), secondIterator.next())) {
                        return false;
                    }
                }

                return true;
            }

            case final Set<?> firstSet when second instanceof final Set<?> secondSet -> {
                return this.deepEqualsUnordered(firstSet, secondSet);
            }

            case final Map<?, ?> firstMap when second instanceof final Map<?, ?> secondMap -> {
                return this.deepEqualsUnordered(firstMap.entrySet(), secondMap.entrySet());
            }

            case final Map.Entry<?, ?> firstEntry when second instanceof final Map.Entry<?, ?> secondEntry -> {
                return this.deepEquals(firstEntry.getKey(), secondEntry.getKey()) && this.deepEquals(firstEntry.getValue(), secondEntry.getValue());
            }

            case final Object[] firstArray when second instanceof final Object[] secondArray -> {
                if (firstArray.length != secondArray.length) {
                    return false;
                }

                for (int index = 0; index < firstArray.length; index++) {
                    if (!this.deepEquals(firstArray[index], secondArray[index])) {
                        return false;
                    }
                }

                return true;
            }

            default -> {}
        }

        if (Objects.deepEquals(first, second)) {
            return true;
        }

        final Class<?> type = first.getClass();

        return type == second.getClass() && !type.isArray() && !isImmutable(first) && JsonCodec.tree(first).equals(JsonCodec.tree(second));
    }

    private static boolean isImmutable(final Object value) {
        return value instanceof String || value instanceof UUID || value instanceof Enum<?> || value instanceof Boolean || value instanceof Character || value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long || value instanceof Float || value instanceof Double || value instanceof BigInteger || value instanceof BigDecimal || value instanceof java.time.Instant || value instanceof java.time.LocalDate || value instanceof java.time.LocalDateTime || value instanceof java.time.LocalTime || value instanceof java.time.OffsetDateTime;
    }

    private boolean deepEqualsUnordered(final Collection<?> first, final Collection<?> second) {
        if (first.size() != second.size()) {
            return false;
        }

        if (first.equals(second)) {
            return true;
        }

        final List<?> remaining = new ArrayList<>(second);

        for (final Object value : first) {
            boolean matched = false;

            final Iterator<?> iterator = remaining.iterator();

            while (iterator.hasNext()) {
                if (this.deepEquals(value, iterator.next())) {
                    iterator.remove();

                    matched = true;

                    break;
                }
            }

            if (!matched) {
                return false;
            }
        }

        return remaining.isEmpty();
    }

    private <Value> boolean matchesValue(final Property<E, Value> property, final Object first, final Object second) {
        if (first == second) {
            return true;
        }

        if (first == null || second == null) {
            return false;
        }

        final ValueConverter<Value, ?> valueConverter = property.getValueConverter();

        if (valueConverter != null) {
            return this.deepEquals(valueConverter.serialize(property.getValueType().cast(first)), valueConverter.serialize(property.getValueType().cast(second)));
        }

        return this.deepEquals(first, second);
    }
}