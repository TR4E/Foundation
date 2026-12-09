package me.trae.foundation.database.api.query;

import lombok.Getter;

@Getter
public final class Limit {

    private final int value;

    public Limit(final int value) {
        if (value < 1) {
            throw new IllegalArgumentException("Query limit must be positive");
        }

        this.value = value;
    }
}