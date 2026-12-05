package me.trae.foundation.database.api.storage;

import lombok.Getter;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.tenant.TenantScope;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

final class StorageDefaultsTest {

    @Test
    void unsupportedConditionalOperationsDoNotAttemptUnconditionalWrites() {
        final Storage<?, ?> storage = mock(Storage.class, CALLS_REAL_METHODS);

        assertThrows(UnsupportedOperationException.class, () -> storage.saveIfAbsentOrEqual(null, null));
        assertThrows(UnsupportedOperationException.class, () -> storage.deleteIfEqual(null, null));

        verify(storage, never()).save(any(), any());
        verify(storage, never()).delete(any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void entityStorageDefaultPreservesNamespaceAndTenantScope() {
        final StorageProvider provider = mock(StorageProvider.class, CALLS_REAL_METHODS);
        final Storage<UUID, Item> storage = mock(Storage.class);

        when(provider.<UUID, Item>create("items", TenantScope.ISOLATED)).thenReturn(storage);

        assertSame(storage, provider.createEntityStorage(Item.class, "items", Map.of(), TenantScope.ISOLATED));
        assertThrows(UnsupportedOperationException.class, () -> provider.createIndex("items", TenantScope.ISOLATED));
    }

    private static final class Item implements Entity {

        @Getter
        private final UUID id;

        private Item(final UUID id) {
            this.id = id;
        }
    }
}