package me.trae.foundation.database.engine.integration;

import lombok.Getter;
import lombok.Setter;
import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.converter.ValueConverter;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.index.IndexType;
import me.trae.foundation.database.api.property.Property;
import me.trae.foundation.database.api.property.PropertyTag;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.holder.EntityHolder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(25)
final class UnifiedLegacyConvertedGroupTest {

    @ParameterizedTest
    @EnumSource(Tier.class)
    void convertedGroupMovesBetweenKeysAndNullWithoutSharingMutableValues(final Tier tier) {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("converter", Set.of(tier));

            try (node.engine) {
                final EntityHolder<Label> holder = new EntityHolder<>(node.engine, Label.class, Properties.class, environment.namespace, environment.namespace, Set.of(tier), TenantScope.SHARED, CoherenceScope.STANDALONE) {};
                final Label first = new Label(UUID.randomUUID());
                final Label second = new Label(UUID.randomUUID());
                final StringBuilder source = new StringBuilder("old");

                first.setGroup(source);
                second.setGroup(new StringBuilder("old"));
                holder.save(first, () -> {}, error -> fail("First save failed", error));
                holder.save(second, () -> {}, error -> fail("Second save failed", error));

                source.append("-caller");
                holder.findById(first.getId()).orElseThrow().getGroup().append("-reader");
                assertGroup(holder, "old", Set.of(first.getId(), second.getId()));
                assertEquals("old", holder.findById(first.getId()).orElseThrow().getGroup().toString());

                holder.update(first, label -> label.setGroup(null), () -> {}, error -> fail("Clearing group failed", error));
                assertGroup(holder, "old", Set.of(second.getId()));
                assertNull(holder.findById(first.getId()).orElseThrow().getGroup());

                final StringBuilder replacement = new StringBuilder("new");
                holder.update(first, label -> label.setGroup(replacement), () -> {}, error -> fail("Moving group failed", error));
                replacement.append("-caller");

                holder.delete(second, () -> {}, error -> fail("Deletion failed", error));
                assertGroup(holder, "old", Set.of());
                assertGroup(holder, "new", Set.of(first.getId()));

                if (tier == Tier.REDIS) {
                    final String index = "%s:index:category".formatted(environment.namespace);
                    assertTrue(node.engine.getStorageProvider(tier).createIndex(index, TenantScope.SHARED).get("old").isEmpty());
                    assertEquals(Set.of(first.getId()), node.engine.getStorageProvider(tier).createIndex(index, TenantScope.SHARED).get("new"));
                }

                if (tier == Tier.POSTGRES) {
                    assertEquals("new", node.postgres.getContext().fetchSingle("select category from {0} where id = {1}", DSL.name("public", environment.namespace), DSL.val(first.getId())).get(0, String.class));
                }
            }
        }
    }

    private static void assertGroup(final EntityHolder<Label> holder, final String value, final Set<UUID> expected) {
        assertEquals(expected, Set.copyOf(holder.findAllByProperty(Properties.GROUP, new StringBuilder(value)).stream().map(Label::getId).toList()));
    }

    @Getter
    @Setter
    public static final class Label implements Entity {

        private final UUID id;

        private StringBuilder group;

        public Label(final UUID id) {
            this.id = id;
        }
    }

    public static final class Properties {

        public static final Property<Label, StringBuilder> GROUP = Property.create(Label.class, StringBuilder.class, "category", Label::getGroup, Label::setGroup, Set.of(PropertyTag.INDEX_GROUP), IndexType.BTREE, new GroupConverter());
    }

    private static final class GroupConverter implements ValueConverter<StringBuilder, String> {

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