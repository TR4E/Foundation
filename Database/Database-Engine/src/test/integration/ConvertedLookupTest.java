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
import me.trae.foundation.database.engine.DatabaseEngine;
import me.trae.foundation.database.engine.holder.EntityHolder;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
public final class ConvertedLookupTest {

    @ParameterizedTest
    @EnumSource(value = Tier.class, names = {"POSTGRES", "REDIS"})
    void uniqueLookupReturnsConverterValueWithoutIdentityEquality(final Tier tier) {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final DatabaseEngine engine = environment.open("tenant", Set.of(tier)).engine;
            final LabelHolder holder = new LabelHolder(engine, environment.namespace, tier);
            final Label item = new Label(UUID.randomUUID());

            item.setValue(new StringBuilder("same"));

            holder.save(item, () -> {}, error -> fail("Save failed", error));

            assertEquals("same", holder.findById(item.getId(), tier).orElseThrow().getValue().toString());

            if (tier == Tier.POSTGRES) {
                assertEquals(Set.of(item.getId()), Set.copyOf(holder.findAllByProperty(Properties.VALUE, new StringBuilder("same"), tier).stream().map(Entity::getId).toList()));
            } else {
                final String indexNamespace = "%s:index:label".formatted(environment.namespace);

                assertEquals(item.getId(), engine.getStorageProvider(tier).<String, UUID>create(indexNamespace, TenantScope.SHARED).get("same").orElseThrow());
            }

            final Label found = holder.findByProperty(Properties.VALUE, new StringBuilder("same"), tier).orElse(null);

            assertNotNull(found, "The indexed value matches the stored representation");
            assertEquals(item.getId(), found.getId());
        }
    }

    @Getter
    @Setter
    public static final class Label implements Entity {

        private final UUID id;

        private StringBuilder value;

        public Label(final UUID id) {
            this.id = id;
        }
    }

    public static final class Properties {

        public static final Property<Label, StringBuilder> VALUE = Property.create(Label.class, StringBuilder.class, "label", Label::getValue, Label::setValue, Set.of(PropertyTag.INDEX_UNIQUE), IndexType.UNIQUE, new LabelConverter());
    }

    private static final class LabelHolder extends EntityHolder<Label> {

        private LabelHolder(final DatabaseEngine engine, final String namespace, final Tier tier) {
            super(engine, Label.class, Properties.class, namespace, namespace, Set.of(tier), TenantScope.SHARED, CoherenceScope.STANDALONE);
        }
    }

    private static final class LabelConverter implements ValueConverter<StringBuilder, String> {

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