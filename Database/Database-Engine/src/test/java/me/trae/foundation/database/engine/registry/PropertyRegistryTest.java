package me.trae.foundation.database.engine.registry;

import lombok.Getter;
import lombok.Setter;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.property.Property;
import me.trae.foundation.database.api.property.PropertyTag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public final class PropertyRegistryTest {

    @Test
    void copiesNestedArraysAndMapsAndFiltersMemoryFromPersistentChanges() {
        final PropertyRegistry<Item> registry = new PropertyRegistry<>(Item.class, Properties.class);
        final Item original = new Item(UUID.randomUUID());

        original.setPayload(Map.of("bytes", new byte[]{1, 2}));

        final Item copy = registry.copy(original);
        final byte[] originalBytes = byte[].class.cast(original.getPayload().get("bytes"));
        final byte[] copiedBytes = byte[].class.cast(copy.getPayload().get("bytes"));

        assertEquals(original.getId(), copy.getId());
        assertEquals("payload", registry.getName(Properties.PAYLOAD));
        assertSame(Properties.MEMORY, registry.getProperty("memory"));
        assertArrayEquals(originalBytes, copiedBytes);
        assertNotSame(originalBytes, copiedBytes);

        copiedBytes[0] = 9;
        copy.setMemory(new Object());

        assertArrayEquals(new byte[]{1, 2}, originalBytes);
        assertNull(original.getMemory());
        assertEquals(Set.of("payload", "memory"), registry.changes(original, copy, false).keySet());
        assertEquals(Set.of("payload"), registry.changes(original, copy, true).keySet());
        assertEquals(Set.of("payload"), registry.encode(copy, true).keySet());

        final Item detached = registry.copy(copy);

        assertNotNull(detached.getMemory());
        assertNotSame(copy.getMemory(), detached.getMemory());

        assertThrows(IllegalArgumentException.class, () -> registry.getProperty("unregistered"));
    }

    @Test
    void copyingAnUnchangedNestedArrayDoesNotMarkItsPropertyDirty() {
        final PropertyRegistry<Item> registry = new PropertyRegistry<>(Item.class, Properties.class);
        final Item item = new Item(UUID.randomUUID());

        item.setPayload(Map.of("bytes", new byte[]{1, 2}));

        assertTrue(registry.changes(item, registry.copy(item), false).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(classes = {BlankName.class, ConflictingTags.class, NullProperty.class})
    void rejectsInvalidDeclarations(final Class<?> propertyType) {
        assertThrows(IllegalArgumentException.class, () -> new PropertyRegistry<>(Item.class, propertyType));
    }

    @Test
    void rejectsDuplicateNamesAndMissingUuidConstructor() {
        assertThrows(IllegalStateException.class, () -> new PropertyRegistry<>(Item.class, DuplicateNames.class));
        assertThrows(IllegalStateException.class, () -> new PropertyRegistry<>(MissingConstructor.class, MissingConstructor.class));
    }

    @Getter
    @Setter
    public static final class Item implements Entity {

        private final UUID id;

        private Map<String, Object> payload;
        private Object memory;

        public Item(final UUID id) {
            this.id = id;
        }
    }

    public static final class Properties {

        @SuppressWarnings({"rawtypes", "unchecked"})
        public static final Property<Item, Map<String, Object>> PAYLOAD = Property.create(Item.class, (Class) Map.class, "payload", Item::getPayload, Item::setPayload, Set.of());

        public static final Property<Item, Object> MEMORY = Property.create(Item.class, Object.class, "memory", Item::getMemory, Item::setMemory, Set.of(PropertyTag.MEMORY));
    }

    public static final class BlankName {

        public static final Property<Item, Object> MEMORY = Property.create(Item.class, Object.class, " ", Item::getMemory, Item::setMemory, Set.of());
    }

    public static final class ConflictingTags {

        public static final Property<Item, Object> MEMORY = Property.create(Item.class, Object.class, "memory", Item::getMemory, Item::setMemory, Set.of(PropertyTag.INDEX_UNIQUE, PropertyTag.INDEX_GROUP));
    }

    public static final class NullProperty {

        public static final Property<Item, Object> MEMORY = null;
    }

    public static final class DuplicateNames {

        public static final Property<Item, Object> FIRST = Properties.MEMORY, SECOND = Properties.MEMORY;
    }

    public static final class MissingConstructor implements Entity {

        @Getter
        private final UUID id;

        private MissingConstructor() {
            this.id = UUID.randomUUID();
        }
    }
}