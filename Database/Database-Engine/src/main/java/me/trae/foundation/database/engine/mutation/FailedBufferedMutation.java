package me.trae.foundation.database.engine.mutation;

import me.trae.foundation.database.api.entity.Entity;

public record FailedBufferedMutation<E extends Entity>(BufferedMutation<E> mutation, Throwable cause) {
}