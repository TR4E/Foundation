package me.trae.foundation.database.engine.mutation;

import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.property.Property;

import java.util.Map;

public record BufferedMutation<E extends Entity>(E entity, Map<Property<E, ?>, Number> changes) {
}