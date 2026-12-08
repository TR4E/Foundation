package me.trae.foundation.database.api.coherence;

import java.util.Collection;
import java.util.UUID;
import java.util.function.Predicate;

public interface CoherenceChannel {

    void retain(final Collection<UUID> ids);

    void release(final Collection<UUID> ids);

    void beginBulk();

    void endBulk();

    void prune(final Predicate<UUID> retained);

    void publish(final UUID id, final boolean deleted);

    void close();
}