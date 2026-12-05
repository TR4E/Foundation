package me.trae.foundation.database.api.property;

import lombok.Getter;
import me.trae.foundation.database.api.converter.ValueConverter;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.index.IndexType;
import org.junit.jupiter.api.Test;

import java.util.EnumSet;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class PropertyTest {

    @Test
    void snapshotsTagsAndDelegatesAccessors() {
        final Set<PropertyTag> tags = EnumSet.of(PropertyTag.INDEX_GROUP);
        final Property<Item, Integer> property = Property.create(Item.class, Integer.class, "count", item -> item.count, (item, count) -> item.count = count, tags, IndexType.BTREE);

        tags.clear();

        final UUID id = UUID.randomUUID();
        final Item item = new Item(id);

        assertEquals(id, item.getId());
        assertEquals(Item.class, property.getEntityType());
        assertEquals("count", property.getFieldName());
        assertEquals(IndexType.BTREE, property.getIndexType());
        assertEquals(Integer.class, property.getStoredType());
        assertTrue(property.hasTag(PropertyTag.INDEX_GROUP));
        assertThrows(UnsupportedOperationException.class, () -> property.getTags().clear());

        property.set(item, 37);

        assertEquals(37, property.get(item));

        property.set(item, null);

        assertNull(property.get(item));
    }

    @Test
    void exposesConverterAndUsesItsStoredType() {
        final ValueConverter<Integer, String> converter = new ValueConverter<>() {

            @Override
            public Class<Integer> getValueType() {
                return Integer.class;
            }

            @Override
            public Class<String> getStoredType() {
                return String.class;
            }

            @Override
            public String serialize(final Integer value) {
                return value.toString();
            }

            @Override
            public Integer deserialize(final String stored) {
                return Integer.valueOf(stored);
            }
        };

        final Property<Item, Integer> property = Property.create(Item.class, Integer.class, "count", item -> item.count, (item, count) -> item.count = count, Set.of(), converter);

        assertEquals(Integer.class, property.getValueType());
        assertEquals(String.class, property.getStoredType());
        assertSame(converter, property.getValueConverter());
        assertNull(property.getIndexType());
    }

    private static final class Item implements Entity {

        @Getter
        private final UUID id;

        private Integer count;

        private Item(final UUID id) {
            this.id = id;
        }
    }
}