package me.trae.foundation.database.api.write;

import lombok.Getter;
import me.trae.foundation.database.api.key.EntityKey;

import java.util.List;

@Getter
public final class DeleteWrite extends Write {

    private final String deletionToken;

    public DeleteWrite(final EntityKey key, final long expectedVersion, final String deletionToken) {
        super(key, WriteKind.DELETE, List.of(), expectedVersion);
        this.deletionToken = deletionToken;
    }
}