package me.trae.foundation.database.postgres.write;

import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import me.trae.foundation.database.api.key.EntityKey;

@EqualsAndHashCode
@RequiredArgsConstructor
@Getter
public final class CounterKey {

    private final EntityKey key;
    private final String column;
}