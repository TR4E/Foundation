package me.trae.foundation.database.api.storage;

import me.trae.foundation.database.api.coherence.CoherenceChannel;

import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;

public interface DistributedStorageProvider extends StorageProvider {

    <Value> Value execute(final String namespace, final UUID id, final Supplier<Value> supplier);

    void verifyLease();

    Consumer<UUID> openChannel(final String namespace, final Consumer<UUID> listener);

    default BiConsumer<UUID, Boolean> openChannel(final String namespace, final Consumer<UUID> listener, final Consumer<UUID> deletionListener) {
        throw new UnsupportedOperationException("Deletion notifications are not supported");
    }

    CoherenceChannel openTargetedChannel(final String namespace, final Consumer<UUID> listener, final Consumer<UUID> deletionListener, final Consumer<UUID> bulkListener);
}