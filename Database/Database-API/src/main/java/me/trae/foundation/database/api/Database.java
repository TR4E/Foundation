package me.trae.foundation.database.api;

import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.holder.Holder;
import me.trae.foundation.database.api.storage.StorageProvider;
import me.trae.foundation.database.api.tier.Tier;

import java.util.Set;
import java.util.function.BooleanSupplier;

public interface Database extends AutoCloseable {

    String getTenant();

    Set<Tier> getAvailableTiers();

    boolean isAvailable(final Tier tier);

    StorageProvider getStorageProvider(final Tier tier);

    <E extends Entity> void registerHolder(final Holder<E> holder);

    <E extends Entity> Holder<E> getHolder(final Class<E> entityType);

    void registerBufferedMutation(final Runnable flush, final BooleanSupplier pending, final Runnable close);

    void requireOpen();

    @Override
    void close();
}