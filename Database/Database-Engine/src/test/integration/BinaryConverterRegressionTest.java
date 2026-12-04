package me.trae.foundation.database.engine.integration;

import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.converter.ValueConverter;
import me.trae.foundation.database.api.index.IndexType;
import me.trae.foundation.database.api.property.Property;
import me.trae.foundation.database.api.property.PropertyTag;
import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.holder.EntityHolder;
import me.trae.foundation.database.engine.integration.ConvertedLookupTest.Label;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.engine.registry.PropertyRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(25)
public final class BinaryConverterRegressionTest {

    @Test
    void changesCompareFreshlyEncodedArraysAndDistinguishNullTransitions() {
        final PropertyRegistry<Label> registry = new PropertyRegistry<>(Label.class, Properties.class);
        final Label previous = label(null);
        final Label changed = registry.copy(previous);

        assertTrue(registry.changes(previous, changed, true).isEmpty());

        previous.setValue(new StringBuilder("same"));
        changed.setValue(new StringBuilder("same"));

        assertNotSame(previous.getValue(), changed.getValue());
        assertNotSame(Properties.CODE.getValueConverter().serialize(previous.getValue()), Properties.CODE.getValueConverter().serialize(changed.getValue()));
        assertTrue(registry.changes(previous, changed, true).isEmpty());

        changed.getValue().append("-changed");

        assertEquals("same-changed", registry.changes(previous, changed, true).get("code").toString());

        changed.setValue(null);

        final Map<String, Object> cleared = registry.changes(previous, changed, true);

        assertEquals(Set.of("code"), cleared.keySet());
        assertNull(cleared.get("code"));
        assertEquals("same", registry.changes(changed, previous, true).get("code").toString());
    }

    @Test
    void localUniqueIndexUsesBinaryContentsAndReleasesKeyWhenCleared() {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final EntityHolder<Label> holder = holder(environment, Set.of(Tier.LOCAL), CoherenceScope.STANDALONE);
            final Label owner = label("same");
            final Label duplicate = label("same");
            final AtomicInteger rejected = new AtomicInteger(0);

            save(holder, owner);
            save(holder, label(null));

            assertEquals(owner.getId(), holder.findByProperty(Properties.CODE, new StringBuilder("same")).orElseThrow().getId());

            holder.save(duplicate, () -> fail("Accepted equal serialized bytes"), failure -> {
                assertInstanceOf(IllegalStateException.class, failure);

                rejected.incrementAndGet();
            });

            assertEquals(1, rejected.get());
            assertTrue(holder.findById(duplicate.getId()).isEmpty());

            holder.update(owner, entry -> entry.setValue(null), () -> {}, failure -> fail("Clear failed", failure));

            assertNull(holder.findById(owner.getId()).orElseThrow().getValue());
            assertTrue(holder.findByProperty(Properties.CODE, new StringBuilder("same")).isEmpty());

            save(holder, duplicate);

            assertEquals(duplicate.getId(), holder.findByProperty(Properties.CODE, new StringBuilder("same")).orElseThrow().getId());
        }
    }

    @Test
    void binaryConverterRecoveryRunsCallbackOnceAndCommitsOnlyActualChange() {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Set<Tier> tiers = Set.of(Tier.POSTGRES, Tier.REDIS);
            final Node node = environment.open("writer", tiers);
            final EntityHolder<Label> holder = holder(node, environment.namespace, tiers, CoherenceScope.DISTRIBUTED);
            final Label target = label("original");
            final AtomicInteger calls = new AtomicInteger(0);

            save(holder, target);

            final long before = revision(node, environment.namespace, target.getId());

            holder.update(target, entry -> {
                assertEquals(1, calls.incrementAndGet());

                entry.setValue(new StringBuilder("original"));
            }, () -> {}, failure -> fail("Equivalent update failed", failure));

            assertEquals(before, revision(node, environment.namespace, target.getId()));

            final Storage<byte[], UUID> index = node.engine.getStorageProvider(Tier.REDIS).create("%s:index:code".formatted(environment.namespace), TenantScope.SHARED);

            index.save(bytes("available"), UUID.randomUUID());

            final AtomicInteger success = new AtomicInteger(0);

            holder.update(target, entry -> {
                assertEquals(2, calls.incrementAndGet());

                entry.setValue(new StringBuilder("available"));
            }, success::incrementAndGet, failure -> fail("Reservation recovery failed", failure));

            assertEquals(2, calls.get());
            assertEquals(1, success.get());
            assertEquals(before + 1L, revision(node, environment.namespace, target.getId()));
            assertEquals(target.getId(), index.get(bytes("available")).orElseThrow());
            assertTrue(index.get(bytes("original")).isEmpty());
            assertEquals(target.getId(), holder.findByProperty(Properties.CODE, new StringBuilder("available"), Tier.POSTGRES).orElseThrow().getId());
            assertEquals(target.getId(), holder.findByProperty(Properties.CODE, new StringBuilder("available"), Tier.REDIS).orElseThrow().getId());
        }
    }

    private static EntityHolder<Label> holder(final Node node, final String namespace, final Set<Tier> tiers, final CoherenceScope coherenceScope) {
        return new EntityHolder<>(node.engine, Label.class, Properties.class, namespace, namespace, tiers, TenantScope.SHARED, coherenceScope) {};
    }

    private static EntityHolder<Label> holder(final EngineIntegrationEnvironment environment, final Set<Tier> tiers, final CoherenceScope coherenceScope) {
        return holder(environment.open("writer", tiers), environment.namespace, tiers, coherenceScope);
    }

    private static Label label(final String text) {
        final Label label = new Label(UUID.randomUUID());

        label.setValue(text == null ? null : new StringBuilder(text));

        return label;
    }

    private static void save(final EntityHolder<Label> holder, final Label label) {
        holder.save(label, () -> {}, failure -> fail("Save failed", failure));
    }

    private static long revision(final Node node, final String tableName, final UUID id) {
        return node.postgres.getContext().fetchSingle("select revision from %s where id = ?".formatted(tableName), id).get(0, Long.class);
    }

    private static byte[] bytes(final String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    public static final class Properties {

        public static final Property<Label, StringBuilder> CODE = Property.create(Label.class, StringBuilder.class, "code", Label::getValue, Label::setValue, Set.of(PropertyTag.INDEX_UNIQUE), IndexType.UNIQUE, new BinaryConverter());
    }

    private static final class BinaryConverter implements ValueConverter<StringBuilder, byte[]> {

        @Override
        public Class<StringBuilder> getValueType() {
            return StringBuilder.class;
        }

        @Override
        public Class<byte[]> getStoredType() {
            return byte[].class;
        }

        @Override
        public byte[] serialize(final StringBuilder value) {
            return bytes(value.toString());
        }

        @Override
        public StringBuilder deserialize(final byte[] stored) {
            return new StringBuilder(new String(stored, StandardCharsets.UTF_8));
        }
    }
}