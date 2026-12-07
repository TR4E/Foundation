package me.trae.foundation.database.engine.integration;

import me.trae.foundation.database.api.cache.LocalCachePolicy;
import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.property.Property;
import me.trae.foundation.database.api.property.PropertyTag;
import me.trae.foundation.database.api.storage.ExpiringStorage;
import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.DatabaseEngine;
import me.trae.foundation.database.engine.integration.CacheFixture.Holder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Properties;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

final class CacheConfigurationTest {

    @Test
    void storageTierScopeAndPolicyMatrixKeepsAuthority() throws Exception {
        final List<Set<Tier>> tierSets = List.of(Set.of(Tier.LOCAL), Set.of(Tier.REDIS), Set.of(Tier.POSTGRES), Set.of(Tier.LOCAL, Tier.REDIS), Set.of(Tier.LOCAL, Tier.POSTGRES), Set.of(Tier.REDIS, Tier.POSTGRES), CacheFixture.ALL);

        for (final Set<Tier> tiers : tierSets) {
            for (final TenantScope tenant : TenantScope.values()) {
                try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
                    final Node node = environment.open("matrix", tiers);
                    try (final DatabaseEngine engine = node.engine) {
                        for (final CoherenceScope coherence : CoherenceScope.values()) {
                            for (final LocalCachePolicy policy : LocalCachePolicy.values()) {
                                if (coherence == CoherenceScope.DISTRIBUTED && !tiers.contains(Tier.REDIS)) {
                                    assertThrows(IllegalArgumentException.class, () -> new Holder(node, environment.namespace, tenant, coherence, policy, CacheFixture.SHORT, CacheFixture.SHORT, CacheFixture.Fields.class));
                                    continue;
                                }

                                final Holder holder = new Holder(node, environment.namespace, tenant, coherence, policy, CacheFixture.SHORT, CacheFixture.SHORT, CacheFixture.Fields.class);
                                final Item item = CacheFixture.item(policy.name());
                                final Tier authority = tiers.contains(Tier.POSTGRES) ? Tier.POSTGRES : tiers.contains(Tier.REDIS) ? Tier.REDIS : Tier.LOCAL;

                                EngineIntegrationEnvironment.save(holder, item);
                                Thread.sleep(CacheFixture.SHORT.toMillis() + 10L);
                                holder.expireLocal();
                                holder.expireRedis(() -> false);
                                assertTrue(CacheFixture.store(holder, authority).contains(item.getId()));
                                if (authority == Tier.REDIS) {
                                    assertEquals(0L, node.redis.getCommands().zcard(CacheFixture.redis(holder).getNamespace() + ":cache:expiry"));
                                }
                                assertEquals(item.getId(), holder.findById(item.getId()).orElseThrow().getId());
                                EngineIntegrationEnvironment.delete(holder, item);
                                assertFalse(CacheFixture.store(holder, authority).contains(item.getId()));
                                System.out.printf("cache_matrix,%s,%s,%s,%s,PASS%n", tiers.toString().replace(',', '+'), tenant, coherence, policy);
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    void memoryOnlyCacheCopiesAreProtectedAndUnsupportedPoliciesAreRejected() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node local = environment.open("local", Set.of(Tier.LOCAL, Tier.POSTGRES));
            final Node remote = environment.open("remote", CacheFixture.ALL);
            try (final DatabaseEngine localEngine = local.engine; final DatabaseEngine remoteEngine = remote.engine) {
                for (final LocalCachePolicy policy : List.of(LocalCachePolicy.MANUAL, LocalCachePolicy.HYBRID)) {
                    assertThrows(IllegalArgumentException.class, () -> new Holder(local, environment.namespace, TenantScope.SHARED, CoherenceScope.STANDALONE, policy, CacheFixture.SHORT, CacheFixture.SHORT, Properties.class));
                }
                final Holder holder = new Holder(remote, environment.namespace, TenantScope.SHARED, CoherenceScope.DISTRIBUTED, LocalCachePolicy.AUTOMATIC, CacheFixture.SHORT, CacheFixture.SHORT, Properties.class);
                remoteEngine.registerHolder(holder);
                final Item item = CacheFixture.item("memory");
                item.setMemory("retained");

                EngineIntegrationEnvironment.save(holder, item);
                Thread.sleep(CacheFixture.SHORT.toMillis() * 2L);
                holder.expireLocal();
                holder.expireRedis(() -> false);
                assertFalse(CacheFixture.store(holder, Tier.LOCAL).contains(item.getId()));
                assertEquals(0L, remote.redis.getCommands().zcard(CacheFixture.redis(holder).getNamespace() + ":cache:expiry"));
                assertEquals("retained", holder.findById(item.getId()).orElseThrow().getMemory());
                assertEquals("retained", CacheFixture.store(holder, Tier.LOCAL).get(item.getId()).orElseThrow().getMemory());

                final Holder localOnlyCopy = new Holder(local, environment.namespace, TenantScope.SHARED, CoherenceScope.STANDALONE, LocalCachePolicy.AUTOMATIC, CacheFixture.SHORT, CacheFixture.SHORT, Properties.class);
                localEngine.registerHolder(localOnlyCopy);
                final Item localItem = CacheFixture.item("local-memory");
                localItem.setMemory("retained locally");
                EngineIntegrationEnvironment.save(localOnlyCopy, localItem);
                Thread.sleep(CacheFixture.SHORT.toMillis() + 10L);
                localOnlyCopy.expireLocal();
                assertEquals("retained locally", CacheFixture.store(localOnlyCopy, Tier.LOCAL).get(localItem.getId()).orElseThrow().getMemory());
            }
        }
    }

    @Test
    void redisKeepsUniqueOwnerWhenPostgresHasNoUniqueIndex() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("index-owner", CacheFixture.ALL);
            try (final DatabaseEngine engine = node.engine) {
                final Holder holder = new Holder(node, environment.namespace, TenantScope.SHARED, CoherenceScope.DISTRIBUTED, LocalCachePolicy.AUTOMATIC, CacheFixture.SHORT, CacheFixture.SHORT, OwnershipFields.class);
                engine.registerHolder(holder);
                final Item item = CacheFixture.item("retained-owner");
                final ExpiringStorage<UUID, Item> redis = CacheFixture.redis(holder);
                final Storage<String, UUID> owners = engine.getStorageProvider(Tier.REDIS).create(environment.namespace + ":index:code", TenantScope.SHARED);

                EngineIntegrationEnvironment.save(holder, item);
                CacheFixture.await(Duration.ofSeconds(5L), () -> redis.isExpired(item.getId()));
                holder.expireRedis(() -> false);
                assertFalse(redis.contains(item.getId()));
                assertEquals(item.getId(), owners.get(item.getCode()).orElseThrow());

                final Item duplicate = CacheFixture.item(item.getCode());
                holder.save(duplicate, () -> fail("Duplicate committed after expiration"), failure -> assertNotNull(failure));
                assertEquals(0L, CacheFixture.rows(node, environment.namespace, duplicate.getId()));
                assertEquals(item.getId(), owners.get(item.getCode()).orElseThrow());
                EngineIntegrationEnvironment.delete(holder, item);
                assertTrue(owners.get(item.getCode()).isEmpty());
            }
        }
    }

    @Test
    void closeWaitsForExpirationWorkerAndTerminatesBothSchedulers() throws Exception {
        try (final DatabaseEngine engine = new DatabaseEngine("cache-close"); final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final ScheduledExecutorService cache = CacheFixture.scheduler(engine, "cacheExpirationScheduler");
            final ScheduledExecutorService buffer = CacheFixture.scheduler(engine, "bufferedMutationScheduler");
            final CountDownLatch running = new CountDownLatch(1);
            final CountDownLatch release = new CountDownLatch(1);
            cache.submit(() -> {
                running.countDown();
                assertTrue(release.await(10L, TimeUnit.SECONDS));
                return null;
            });
            try {
                assertTrue(running.await(5L, TimeUnit.SECONDS));
                final Future<?> closed = executor.submit(engine::close);
                CacheFixture.await(Duration.ofSeconds(5L), cache::isShutdown);
                assertTrue(buffer.isShutdown());
                assertFalse(closed.isDone());
                release.countDown();
                closed.get(5L, TimeUnit.SECONDS);
                assertTrue(cache.isTerminated());
                assertTrue(buffer.isTerminated());
            } finally {
                release.countDown();
            }
        }
    }

    public static final class OwnershipFields {

        public static final Property<Item, String> CODE = Property.create(Item.class, String.class, "code", Item::getCode, Item::setCode, Set.of(PropertyTag.INDEX_UNIQUE));
    }
}