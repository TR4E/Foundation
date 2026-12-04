package me.trae.foundation.database.api.storage;

import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;

public interface DistributedStorageProvider extends StorageProvider {

    <Value> Value execute(final String namespace, final UUID id, final Supplier<Value> supplier);

    void verifyLease();

    Consumer<UUID> openChannel(final String namespace, final Consumer<UUID> listener);
}