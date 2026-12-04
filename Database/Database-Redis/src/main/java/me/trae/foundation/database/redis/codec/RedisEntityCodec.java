package me.trae.foundation.database.redis.codec;

import me.trae.foundation.database.api.converter.ValueConverter;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.property.Property;

import java.lang.reflect.Constructor;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

public final class RedisEntityCodec<E extends Entity> {

    private final Constructor<E> constructor;

    private final Map<String, Property<E, ?>> propertyMap;

    public RedisEntityCodec(final Class<E> entityType, final Map<String, Property<E, ?>> propertyMap) {
        this.propertyMap = Map.copyOf(propertyMap);

        try {
            this.constructor = entityType.getDeclaredConstructor(UUID.class);

            this.constructor.setAccessible(true);
        } catch (final ReflectiveOperationException exception) {
            throw new IllegalStateException("Failed to resolve constructor for %s".formatted(entityType.getSimpleName()), exception);
        }
    }

    public byte[] encode(final E entity) {
        final Map<String, Object> values = new LinkedHashMap<>();

        values.put("id", entity.getId());

        this.propertyMap.keySet().stream().sorted().forEach(name -> {
            values.put(name, this.encodeProperty(entity, this.propertyMap.get(name)));
        });

        return RedisCodec.encode(values);
    }

    public E decode(final byte[] bytes) {
        final Map<String, Object> values = RedisCodec.decode(bytes);

        try {
            final E entity = this.constructor.newInstance(UUID.class.cast(values.get("id")));

            this.propertyMap.forEach((name, property) -> {
                if (values.containsKey(name)) {
                    this.decodeProperty(entity, property, values.get(name));
                }
            });

            return entity;
        } catch (final ReflectiveOperationException exception) {
            throw new IllegalStateException("Failed to construct entity", exception);
        }
    }

    private <Value> Object encodeProperty(final E entity, final Property<E, Value> property) {
        final Value value = property.get(entity);
        if (value == null) {
            return null;
        }

        final ValueConverter<Value, ?> valueConverter = property.getValueConverter();

        if (valueConverter != null) {
            return valueConverter.serialize(value);
        }

        return value;
    }

    @SuppressWarnings("unchecked")
    private <Value> void decodeProperty(final E entity, final Property<E, Value> property, final Object value) {
        if (value == null) {
            property.set(entity, null);
            return;
        }

        final ValueConverter<Value, ?> valueConverter = property.getValueConverter();

        if (valueConverter != null) {
            property.set(entity, this.deserialize(valueConverter, value));
            return;
        }

        property.set(entity, (Value) value);
    }

    private <Value, Stored> Value deserialize(final ValueConverter<Value, Stored> valueConverter, final Object value) {
        return valueConverter.deserialize(valueConverter.getStoredType().cast(value));
    }
}