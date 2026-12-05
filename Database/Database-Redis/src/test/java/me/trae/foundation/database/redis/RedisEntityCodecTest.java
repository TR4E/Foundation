package me.trae.foundation.database.redis;

import lombok.Getter;
import lombok.Setter;
import me.trae.foundation.database.api.converter.ValueConverter;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.property.Property;
import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.redis.codec.RedisCodec;
import me.trae.foundation.database.redis.codec.RedisEntityCodec;
import me.trae.foundation.database.redis.driver.RedisDriver;
import me.trae.foundation.database.redis.storage.RedisStorageProvider;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class RedisEntityCodecTest {

    private static final Property<Item, String> NAME = Property.create(Item.class, String.class, "name", Item::getName, Item::setName, Set.of());
    private static final Property<Item, StringBuilder> DESCRIPTION = Property.create(Item.class, StringBuilder.class, "description", Item::getDescription, Item::setDescription, Set.of(), new DescriptionConverter());

    @Test
    void convertedValuesUseStoredRepresentationAndNullBypassesConverter() {
        final RedisEntityCodec<Item> codec = new RedisEntityCodec<>(Item.class, Map.of("name", NAME, "description", DESCRIPTION));
        final Item item = new Item(UUID.randomUUID());

        item.setDescription(new StringBuilder("details"));

        final byte[] bytes = codec.encode(item);
        final Map<?, ?> values = RedisCodec.decode(bytes);
        final Item decoded = codec.decode(bytes);

        assertEquals("details", values.get("description"));
        assertTrue(values.containsKey("name"));
        assertNull(values.get("name"));
        assertEquals(item.getId(), decoded.getId());
        assertEquals("details", decoded.getDescription().toString());
        assertNotSame(item.getDescription(), decoded.getDescription());
        assertNull(decoded.getName());

        item.setDescription(null);

        assertNull(codec.decode(codec.encode(item)).getDescription());
    }

    @Test
    void entityWithoutConverterRoundTripsUsingUuidConstructor() {
        try (final RedisDriver driver = RedisTestEnvironment.createDriver()) {
            driver.open();

            final RedisStorageProvider provider = RedisStorageTest.createProvider(driver, "test");
            final String namespace = "test:%s".formatted(UUID.randomUUID());
            final Storage<UUID, Item> storage = provider.createEntityStorage(Item.class, namespace, Map.of("name", NAME), TenantScope.SHARED);
            final Item item = new Item(UUID.randomUUID());

            item.setName("stored");

            try {
                storage.save(item.getId(), item);

                final Item restored = storage.get(item.getId()).orElseThrow();

                assertEquals(item.getId(), restored.getId());
                assertEquals("stored", restored.getName());
            } finally {
                driver.getCommands().del(namespace);
            }
        }
    }

    @Getter
    @Setter
    private static final class Item implements Entity {

        private final UUID id;

        private String name;
        private StringBuilder description;

        private Item(final UUID id) {
            this.id = id;
        }
    }

    private static final class DescriptionConverter implements ValueConverter<StringBuilder, String> {

        @Override
        public Class<StringBuilder> getValueType() {
            return StringBuilder.class;
        }

        @Override
        public Class<String> getStoredType() {
            return String.class;
        }

        @Override
        public String serialize(final StringBuilder value) {
            return value.toString();
        }

        @Override
        public StringBuilder deserialize(final String stored) {
            return new StringBuilder(stored);
        }
    }
}