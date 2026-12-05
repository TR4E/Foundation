package me.trae.foundation.database.engine.integration;

import lombok.Getter;
import lombok.Setter;
import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.property.Property;
import me.trae.foundation.database.api.property.PropertyTag;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.DatabaseEngine;
import me.trae.foundation.database.engine.holder.EntityHolder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.ItemHolder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(30)
final class LocalEngineTest {

    @Test
    void supportsLargePopulationAndRepeatedConcurrentIndexUpdatesAndDeletes() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment();
             final ExecutorService executor = Executors.newFixedThreadPool(12)) {
            final ItemHolder holder = environment.open("test", Set.of(Tier.LOCAL)).holder(TenantScope.ISOLATED, CoherenceScope.STANDALONE);
            final int population = 1_000;
            final CountDownLatch saved = new CountDownLatch(population);

            final List<Future<Void>> futureList = IntStream.range(0, population).mapToObj(index -> executor.<Void>submit(() -> {
                final Item item = new Item(new UUID(0L, index));

                item.setCode("item-%d".formatted(index));
                item.setGroup("initial");

                EngineIntegrationEnvironment.save(holder, item);
                saved.countDown();

                for (int revision = 1; revision <= 4; revision++) {
                    final String group = "revision-%d".formatted(revision);

                    EngineIntegrationEnvironment.update(holder, item, updated -> updated.setGroup(group));
                }

                assertEquals("revision-4", holder.findById(item.getId()).orElseThrow().getGroup());

                if (index % 2 == 0) {
                    EngineIntegrationEnvironment.delete(holder, item);
                }

                return null;
            })).toList();

            assertTrue(saved.await(15L, TimeUnit.SECONDS));

            for (final Future<?> future : futureList) {
                future.get(5L, TimeUnit.SECONDS);
            }

            assertEquals(population / 2, holder.findAllByProperty(Properties.GROUP, "revision-4").size());
            assertTrue(holder.findAllByProperty(Properties.GROUP, "initial").isEmpty());
            assertTrue(holder.findAllByProperty(Properties.GROUP, "revision-3").isEmpty());

            for (int index = 0; index < population; index++) {
                assertEquals(index % 2 != 0, holder.findByProperty(Properties.CODE, "item-%d".formatted(index)).isPresent());
            }
        }
    }

    @Test
    void localUniqueIndexMatchesByteArraysByContent() {
        final DatabaseEngine engine = new DatabaseEngine("test");
        final BinaryHolder holder = new BinaryHolder(engine);
        final BinaryItem item = new BinaryItem(UUID.randomUUID());

        item.setToken(new byte[]{1, 2});

        holder.save(item, () -> {}, error -> fail("Save failed", error));

        assertEquals(item.getId(), holder.findByProperty(BinaryProperties.TOKEN, new byte[]{1, 2}).map(Entity::getId).orElse(null));
    }

    @Test
    void localUniqueIndexRejectsByteArraysWithDuplicateContent() {
        final DatabaseEngine engine = new DatabaseEngine("test");
        final BinaryHolder holder = new BinaryHolder(engine);
        final BinaryItem item = new BinaryItem(UUID.randomUUID());
        final BinaryItem duplicate = new BinaryItem(UUID.randomUUID());

        item.setToken(new byte[]{1, 2});
        duplicate.setToken(new byte[]{1, 2});

        holder.save(item, () -> {}, error -> fail("Save failed", error));

        holder.save(duplicate, () -> fail("Duplicate token was saved"), error -> assertInstanceOf(IllegalStateException.class, error));

        assertTrue(holder.findById(duplicate.getId()).isEmpty());
    }

    @Getter
    @Setter
    public static final class BinaryItem implements Entity {

        private final UUID id;

        private byte[] token;

        public BinaryItem(final UUID id) {
            this.id = id;
        }
    }

    public static final class BinaryProperties {

        public static final Property<BinaryItem, byte[]> TOKEN = Property.create(BinaryItem.class, byte[].class, "token", BinaryItem::getToken, BinaryItem::setToken, Set.of(PropertyTag.INDEX_UNIQUE));
    }

    private static final class BinaryHolder extends EntityHolder<BinaryItem> {

        private BinaryHolder(final DatabaseEngine engine) {
            super(engine, BinaryItem.class, BinaryProperties.class, "bytes", "bytes", Set.of(Tier.LOCAL), TenantScope.SHARED, CoherenceScope.STANDALONE);
        }
    }
}