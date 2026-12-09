package me.trae.foundation.database.engine.integration;

import me.trae.foundation.database.api.cache.LocalCachePolicy;
import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.property.Property;
import me.trae.foundation.database.api.property.PropertyTag;
import me.trae.foundation.database.api.query.Condition;
import me.trae.foundation.database.api.storage.IndexStorage;
import me.trae.foundation.database.api.storage.ExpiringStorage;
import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.DatabaseEngine;
import me.trae.foundation.database.engine.holder.EntityHolder;
import me.trae.foundation.database.engine.integration.CacheFixture.Holder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Properties;
import org.jooq.Record;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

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
    void memoryUsesNormalLocalAndRedisExpiration() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node remote = environment.open("remote", CacheFixture.ALL);
            try (final DatabaseEngine remoteEngine = remote.engine) {
                final Holder holder = new Holder(remote, environment.namespace, TenantScope.SHARED, CoherenceScope.DISTRIBUTED, LocalCachePolicy.AUTOMATIC, CacheFixture.SHORT, CacheFixture.LONG, Properties.class);
                remoteEngine.registerHolder(holder);
                final Item item = CacheFixture.item("memory");
                final Storage<UUID, Item> local = CacheFixture.store(holder, Tier.LOCAL);
                final ExpiringStorage<UUID, Item> redis = CacheFixture.redis(holder);
                final IndexStorage memoryGroups = remoteEngine.getStorageProvider(Tier.REDIS).createIndex(environment.namespace + ":index:memory", TenantScope.SHARED);

                item.setMemory("cached");

                EngineIntegrationEnvironment.save(holder, item);

                assertEquals(1L, remote.redis.getCommands().zcard(redis.getNamespace() + ":cache:expiry"));
                assertEquals(item.getId(), holder.findByCondition(Properties.MEMORY, Condition.equalTo("cached"), Tier.LOCAL).orElseThrow().getId());

                final Holder ordinary = new Holder(remote, environment.namespace, TenantScope.SHARED, CoherenceScope.STANDALONE, LocalCachePolicy.AUTOMATIC, CacheFixture.SHORT, CacheFixture.LONG, CacheFixture.Fields.class);
                final Item ordinaryItem = CacheFixture.item("ordinary");

                ordinaryItem.setGroup("ordinary");
                EngineIntegrationEnvironment.save(ordinary, ordinaryItem);

                assertEquals(2L, remote.redis.getCommands().zcard(redis.getNamespace() + ":cache:expiry"));
                EngineIntegrationEnvironment.await(Duration.ofSeconds(3L), () -> {
                    holder.expireLocal();
                    return !local.contains(item.getId());
                });
                assertEquals("cached", holder.findById(item.getId()).orElseThrow().getMemory());
                assertEquals(Set.of(item.getId()), memoryGroups.get("cached"));

                redis.saveWithExpiry(item.getId(), item, 1L);
                EngineIntegrationEnvironment.await(Duration.ofSeconds(3L), () -> redis.isExpired(item.getId()));

                assertTrue(redis.contains(item.getId()));
                assertTrue(holder.findByProperty(Properties.MEMORY, "cached", Tier.REDIS).isEmpty());
                assertNull(holder.findAllByProperty(Properties.GROUP, item.getGroup()).iterator().next().getMemory());
                assertTrue(redis.isExpired(item.getId()));

                holder.expireRedis(() -> false);

                assertFalse(redis.contains(item.getId()));
                assertTrue(memoryGroups.get("cached").isEmpty());
                assertNull(holder.findById(item.getId()).orElseThrow().getMemory());
                assertEquals(10, holder.findById(item.getId(), Tier.POSTGRES).orElseThrow().getCount());

                EngineIntegrationEnvironment.update(holder, item, current -> current.setMemory("again"));
                redis.saveWithExpiry(item.getId(), holder.findById(item.getId(), Tier.REDIS).orElseThrow(), 1L);
                EngineIntegrationEnvironment.await(Duration.ofSeconds(3L), () -> redis.isExpired(item.getId()));

                EngineIntegrationEnvironment.update(holder, item, current -> {
                    assertNull(current.getMemory());
                    current.setCount(11);
                });

                assertTrue(memoryGroups.get("again").isEmpty());
                assertEquals(11, holder.findById(item.getId(), Tier.POSTGRES).orElseThrow().getCount());
                assertNull(holder.findById(item.getId()).orElseThrow().getMemory());
            }
        }
    }

    @Test
    void memoryAndOrdinaryPropertiesUseTheSameLocalCachePolicies() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("local", Set.of(Tier.LOCAL, Tier.POSTGRES));

            try (final DatabaseEngine engine = node.engine) {
                for (final LocalCachePolicy policy : LocalCachePolicy.values()) {
                    final Holder memory = new Holder(node, environment.namespace, TenantScope.SHARED, CoherenceScope.STANDALONE, policy, CacheFixture.SHORT, CacheFixture.LONG, Properties.class);
                    final Holder ordinary = new Holder(node, environment.namespace, TenantScope.SHARED, CoherenceScope.STANDALONE, policy, CacheFixture.SHORT, CacheFixture.LONG, CacheFixture.Fields.class);
                    final Storage<UUID, Item> memoryLocal = CacheFixture.store(memory, Tier.LOCAL);
                    final Storage<UUID, Item> ordinaryLocal = CacheFixture.store(ordinary, Tier.LOCAL);
                    final Item first = CacheFixture.item("memory-" + policy);
                    final Item second = CacheFixture.item("ordinary-" + policy);

                    first.setMemory("temporary");

                    EngineIntegrationEnvironment.save(memory, first);
                    EngineIntegrationEnvironment.save(ordinary, second);

                    assertEquals(policy != LocalCachePolicy.MANUAL, memoryLocal.contains(first.getId()));
                    assertEquals(memoryLocal.contains(first.getId()), ordinaryLocal.contains(second.getId()));

                    if (policy != LocalCachePolicy.AUTOMATIC) {
                        memory.pin(memory.findById(first.getId()).orElseThrow());
                        ordinary.pin(ordinary.findById(second.getId()).orElseThrow());
                        memory.expireLocal();
                        ordinary.expireLocal();

                        assertTrue(memory.isPinnedById(first.getId()));
                        assertTrue(ordinary.isPinnedById(second.getId()));
                        assertEquals(policy == LocalCachePolicy.MANUAL ? null : "temporary", memoryLocal.get(first.getId()).orElseThrow().getMemory());

                        memory.unpin(first);
                        ordinary.unpin(second);
                    }

                    if (policy != LocalCachePolicy.MANUAL) {
                        EngineIntegrationEnvironment.await(Duration.ofSeconds(3L), () -> memory.findByProperty(Properties.MEMORY, "temporary", Tier.LOCAL).isEmpty());
                        assertTrue(memoryLocal.contains(first.getId()));
                    }

                    assertNull(memory.findAllByProperty(Properties.CODE, first.getCode()).iterator().next().getMemory());
                    assertNull(memory.findByProperty(Properties.CODE, first.getCode()).orElseThrow().getMemory());

                    EngineIntegrationEnvironment.await(Duration.ofSeconds(3L), () -> {
                        memory.expireLocal();
                        ordinary.expireLocal();
                        return !memoryLocal.contains(first.getId()) && !ordinaryLocal.contains(second.getId());
                    });

                    assertNull(memory.findById(first.getId()).orElseThrow().getMemory());
                    assertEquals(10, ordinary.findById(second.getId()).orElseThrow().getCount());
                }
            }
        }
    }

    @Test
    void memoryValuesRemainAvailableInAuthoritativeCaches() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            for (final Tier tier : List.of(Tier.LOCAL, Tier.REDIS)) {
                final Node node = environment.open(tier.name(), Set.of(tier));

                try (final DatabaseEngine engine = node.engine) {
                    final Holder holder = new Holder(node, environment.namespace, TenantScope.SHARED, CoherenceScope.STANDALONE, LocalCachePolicy.AUTOMATIC, CacheFixture.SHORT, CacheFixture.SHORT, Properties.class);
                    final Item item = CacheFixture.item(tier.name());

                    item.setMemory("authoritative");

                    EngineIntegrationEnvironment.save(holder, item);
                    holder.expireLocal();
                    holder.expireRedis(() -> false);

                    assertEquals("authoritative", holder.findById(item.getId()).orElseThrow().getMemory());
                    assertEquals(item.getId(), holder.findByProperty(Properties.MEMORY, "authoritative", tier).orElseThrow().getId());

                    if (tier == Tier.REDIS) {
                        assertEquals(0L, node.redis.getCommands().zcard(CacheFixture.redis(holder).getNamespace() + ":cache:expiry"));
                    } else {
                        assertTrue(Map.class.cast(RoundSixData.field(EntityHolder.class, holder, "localAccessMap")).isEmpty());
                    }
                }
            }
        }
    }

    @Test
    void localMemoryUniqueValueCanBeReusedAfterExpiration() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("local-unique", Set.of(Tier.LOCAL, Tier.POSTGRES));

            try (final DatabaseEngine engine = node.engine) {
                final Holder holder = new Holder(node, environment.namespace, TenantScope.SHARED, CoherenceScope.STANDALONE, LocalCachePolicy.AUTOMATIC, Duration.ofSeconds(1L), CacheFixture.LONG, MemoryReservationRecoveryTest.Properties.class);
                final Storage<UUID, Item> local = CacheFixture.store(holder, Tier.LOCAL);
                final Item first = CacheFixture.item("first");
                final Item second = CacheFixture.item("second");

                first.setMemory("temporary");
                second.setMemory("temporary");

                EngineIntegrationEnvironment.save(holder, first);
                holder.save(second, () -> fail("Duplicate committed while the MEMORY owner was live"), failure -> assertInstanceOf(IllegalStateException.class, failure));
                assertEquals(0L, CacheFixture.rows(node, environment.namespace, second.getId()));
                EngineIntegrationEnvironment.await(Duration.ofSeconds(3L), () -> holder.findByProperty(MemoryReservationRecoveryTest.Properties.UNIQUE_MEMORY, "temporary", Tier.LOCAL).isEmpty());
                assertTrue(local.contains(first.getId()));

                EngineIntegrationEnvironment.save(holder, second);

                assertEquals(second.getId(), holder.findByProperty(MemoryReservationRecoveryTest.Properties.UNIQUE_MEMORY, "temporary", Tier.LOCAL).orElseThrow().getId());
                assertFalse(local.contains(first.getId()));
                assertEquals(1L, CacheFixture.rows(node, environment.namespace, first.getId()));
            }
        }
    }

    @Test
    void redisMemoryOwnershipCanExpireBeforeLocalOwnership() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("different-deadlines", CacheFixture.ALL);

            try (final DatabaseEngine engine = node.engine) {
                final Holder holder = new Holder(node, environment.namespace, TenantScope.SHARED, CoherenceScope.STANDALONE, LocalCachePolicy.HYBRID, CacheFixture.LONG, CacheFixture.LONG, MemoryReservationRecoveryTest.Properties.class);
                final Property<Item, String> property = MemoryReservationRecoveryTest.Properties.UNIQUE_MEMORY;
                final ExpiringStorage<UUID, Item> redis = CacheFixture.redis(holder);
                final Item first = CacheFixture.item("first");
                final Item second = CacheFixture.item("second");

                first.setMemory("temporary");
                second.setMemory("temporary");

                EngineIntegrationEnvironment.save(holder, first);
                holder.pin(holder.findById(first.getId()).orElseThrow());
                redis.saveWithExpiry(first.getId(), first, 1L);
                EngineIntegrationEnvironment.await(Duration.ofSeconds(3L), () -> redis.isExpired(first.getId()));

                EngineIntegrationEnvironment.save(holder, second);
                holder.expireRedis(() -> false);

                assertEquals(first.getId(), holder.findByProperty(property, "temporary", Tier.LOCAL).orElseThrow().getId());
                assertEquals(second.getId(), holder.findByProperty(property, "temporary", Tier.REDIS).orElseThrow().getId());
                assertTrue(holder.isPinnedById(first.getId()));
                assertFalse(CacheFixture.store(holder, Tier.LOCAL).contains(second.getId()));
                assertEquals(1L, CacheFixture.rows(node, environment.namespace, second.getId()));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectsReassignedMemoryBeforeUpdatingPostgres(final boolean memoryOnly) throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("memory-conflict", CacheFixture.ALL);

            try (final DatabaseEngine engine = node.engine) {
                final Holder holder = new Holder(node, environment.namespace, TenantScope.SHARED, CoherenceScope.STANDALONE, LocalCachePolicy.HYBRID, CacheFixture.LONG, CacheFixture.LONG, memoryOnly ? MemoryOnlyMutationFields.class : MemoryMutationFields.class);
                final Storage<UUID, Item> local = CacheFixture.store(holder, Tier.LOCAL);
                final ExpiringStorage<UUID, Item> redis = CacheFixture.redis(holder);
                final Storage<String, UUID> memoryOwners = engine.getStorageProvider(Tier.REDIS).create(environment.namespace + ":index:memory", TenantScope.SHARED);
                final IndexStorage groups = engine.getStorageProvider(Tier.REDIS).createIndex(environment.namespace + ":index:category", TenantScope.SHARED);
                final Item first = CacheFixture.item("first");
                final Item second = CacheFixture.item("second");

                first.setMemory("temporary");
                second.setMemory("temporary");
                second.setGroup("peer");

                EngineIntegrationEnvironment.save(holder, first);
                holder.pin(holder.findById(first.getId()).orElseThrow());
                expireRedisCopy(holder, redis, first);
                assertTrue(memoryOwners.get("temporary").isEmpty());
                EngineIntegrationEnvironment.save(holder, second);

                final Record before = persistentRow(node, environment.namespace, first.getId());
                final AtomicInteger consumers = new AtomicInteger();
                final AtomicInteger successes = new AtomicInteger();
                final AtomicInteger failures = new AtomicInteger();
                final AtomicReference<Throwable> rejection = new AtomicReference<>();

                holder.update(first, updated -> {
                    consumers.incrementAndGet();
                    assertEquals("temporary", updated.getMemory());
                    updated.setGroup("changed");
                }, successes::incrementAndGet, failure -> {
                    failures.incrementAndGet();
                    rejection.set(failure);
                });

                assertAll(
                        () -> assertEquals(before, persistentRow(node, environment.namespace, first.getId()), "PostgreSQL row and revision"),
                        () -> assertEquals(1, consumers.get()),
                        () -> assertEquals(0, successes.get()),
                        () -> assertEquals(1, failures.get()),
                        () -> assertInstanceOf(IllegalStateException.class, rejection.get()),
                        () -> assertEquals(second.getId(), memoryOwners.get("temporary").orElseThrow()),
                        () -> assertEquals("temporary", redis.get(second.getId()).orElseThrow().getMemory()),
                        () -> assertFalse(redis.contains(first.getId())),
                        () -> assertTrue(holder.isPinnedById(first.getId())),
                        () -> assertEquals("temporary", local.get(first.getId()).orElseThrow().getMemory()),
                        () -> assertEquals("group", local.get(first.getId()).orElseThrow().getGroup()),
                        () -> assertFalse(local.contains(second.getId())),
                        () -> assertTrue(groups.get("changed").isEmpty()),
                        () -> assertEquals(Set.of(second.getId()), groups.get("peer"))
                );
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void persistentUpdateKeepsOrReclaimsUnchangedMemory(final boolean expirePayload) throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("unchanged-memory", CacheFixture.ALL);

            try (final DatabaseEngine engine = node.engine) {
                final Holder holder = new Holder(node, environment.namespace, TenantScope.SHARED, CoherenceScope.STANDALONE, LocalCachePolicy.HYBRID, CacheFixture.LONG, CacheFixture.LONG, MemoryMutationFields.class);
                final ExpiringStorage<UUID, Item> redis = CacheFixture.redis(holder);
                final Storage<String, UUID> memoryOwners = engine.getStorageProvider(Tier.REDIS).create(environment.namespace + ":index:memory", TenantScope.SHARED);
                final Storage<String, UUID> codeOwners = engine.getStorageProvider(Tier.REDIS).create(environment.namespace + ":index:code", TenantScope.SHARED);
                final Item item = CacheFixture.item("owner");

                item.setMemory("temporary");
                EngineIntegrationEnvironment.save(holder, item);
                holder.pin(holder.findById(item.getId()).orElseThrow());

                if (expirePayload) {
                    expireRedisCopy(holder, redis, item);
                    assertTrue(memoryOwners.get("temporary").isEmpty());
                }

                assertEquals(item.getId(), codeOwners.get(item.getCode()).orElseThrow());

                final Record before = persistentRow(node, environment.namespace, item.getId());
                final RoundSixPostgresRetryChecks.Borrows borrows = RoundSixPostgresRetryChecks.track(node);
                final long pointReads = redisCalls(node, "hget");
                final long batchReads = redisCalls(node, "hmget");

                EngineIntegrationEnvironment.update(holder, item, updated -> {
                    assertEquals("temporary", updated.getMemory());
                    updated.setCount(11);
                });

                assertEquals(1, borrows.count());
                assertEquals(1L, redisCalls(node, "hmget") - batchReads);
                assertEquals(expirePayload ? 10L : 7L, redisCalls(node, "hget") - pointReads);

                final Record after = persistentRow(node, environment.namespace, item.getId());
                final Item localValue = CacheFixture.store(holder, Tier.LOCAL).get(item.getId()).orElseThrow();
                final Item redisValue = redis.get(item.getId()).orElseThrow();

                assertEquals(before.get("revision", Long.class) + 1L, after.get("revision", Long.class));
                assertEquals(11, after.get("count", Integer.class));
                assertEquals(11, localValue.getCount());
                assertEquals(11, redisValue.getCount());
                assertEquals("temporary", localValue.getMemory());
                assertEquals("temporary", redisValue.getMemory());
                assertEquals(item.getId(), memoryOwners.get("temporary").orElseThrow());
                assertEquals(item.getId(), codeOwners.get(item.getCode()).orElseThrow());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void changesExpiredMemoryAfterRecoveringTheReservationOnce(final boolean persistentUpdate) throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("retry-memory", CacheFixture.ALL);

            try (final DatabaseEngine engine = node.engine) {
                final Holder holder = new Holder(node, environment.namespace, TenantScope.SHARED, CoherenceScope.STANDALONE, LocalCachePolicy.MANUAL, CacheFixture.LONG, CacheFixture.LONG, MemoryMutationFields.class);
                final ExpiringStorage<UUID, Item> redis = CacheFixture.redis(holder);
                final Storage<String, UUID> memoryOwners = engine.getStorageProvider(Tier.REDIS).create(environment.namespace + ":index:memory", TenantScope.SHARED);
                final Item first = CacheFixture.item("first");
                final Item second = CacheFixture.item("second");

                first.setMemory("old");
                second.setMemory("replacement");
                EngineIntegrationEnvironment.save(holder, first);
                EngineIntegrationEnvironment.save(holder, second);
                holder.pin(holder.findById(first.getId()).orElseThrow());
                expireRedisCopy(holder, redis, first);
                redis.saveWithExpiry(second.getId(), second, 1L);
                EngineIntegrationEnvironment.await(Duration.ofSeconds(3L), () -> redis.isExpired(second.getId()));

                assertEquals(second.getId(), memoryOwners.get("replacement").orElseThrow());

                final Record firstBefore = persistentRow(node, environment.namespace, first.getId());
                final Record secondBefore = persistentRow(node, environment.namespace, second.getId());
                final AtomicInteger consumers = new AtomicInteger();

                EngineIntegrationEnvironment.update(holder, first, updated -> {
                    consumers.incrementAndGet();
                    assertEquals("old", updated.getMemory());
                    updated.setMemory("replacement");

                    if (persistentUpdate) {
                        updated.setCount(11);
                    }
                });

                final Record after = persistentRow(node, environment.namespace, first.getId());
                final Item localValue = CacheFixture.store(holder, Tier.LOCAL).get(first.getId()).orElseThrow();
                final Item redisValue = redis.get(first.getId()).orElseThrow();

                if (persistentUpdate) {
                    assertEquals(firstBefore.get("revision", Long.class) + 1L, after.get("revision", Long.class));
                    assertEquals(11, after.get("count", Integer.class));
                } else {
                    assertEquals(firstBefore, after);
                }

                assertEquals(1, consumers.get());
                assertEquals(after.get("count", Integer.class), localValue.getCount());
                assertEquals(after.get("count", Integer.class), redisValue.getCount());
                assertEquals("replacement", localValue.getMemory());
                assertEquals("replacement", redisValue.getMemory());
                assertTrue(memoryOwners.get("old").isEmpty());
                holder.expireRedis(() -> false);
                assertEquals(first.getId(), memoryOwners.get("replacement").orElseThrow());
                assertEquals(secondBefore, persistentRow(node, environment.namespace, second.getId()));
            }
        }
    }

    @Test
    void rollsBackReclaimedMemoryWhenPostgresRejectsTheUpdate() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("rollback-memory", CacheFixture.ALL);

            try (final DatabaseEngine engine = node.engine) {
                final Holder holder = new Holder(node, environment.namespace, TenantScope.SHARED, CoherenceScope.STANDALONE, LocalCachePolicy.HYBRID, CacheFixture.LONG, CacheFixture.LONG, MemoryMutationFields.class);
                final ExpiringStorage<UUID, Item> redis = CacheFixture.redis(holder);
                final Storage<String, UUID> memoryOwners = engine.getStorageProvider(Tier.REDIS).create(environment.namespace + ":index:memory", TenantScope.SHARED);
                final Storage<String, UUID> codeOwners = engine.getStorageProvider(Tier.REDIS).create(environment.namespace + ":index:code", TenantScope.SHARED);
                final IndexStorage groups = engine.getStorageProvider(Tier.REDIS).createIndex(environment.namespace + ":index:category", TenantScope.SHARED);
                final Storage<UUID, Item> local = CacheFixture.store(holder, Tier.LOCAL);
                final Item item = CacheFixture.item("owner");

                item.setMemory("temporary");
                EngineIntegrationEnvironment.save(holder, item);
                holder.pin(holder.findById(item.getId()).orElseThrow());
                expireRedisCopy(holder, redis, item);

                node.postgres.getContext().execute("alter table {0} add check (count >= 0)", DSL.name("public", environment.namespace));

                final Record before = persistentRow(node, environment.namespace, item.getId());
                final AtomicInteger successes = new AtomicInteger();
                final AtomicInteger failures = new AtomicInteger();
                final AtomicReference<Throwable> rejection = new AtomicReference<>();

                holder.update(item, updated -> {
                    updated.setCount(-1);
                    updated.setCode("rejected");
                    updated.setGroup("rejected");
                }, successes::incrementAndGet, failure -> {
                    failures.incrementAndGet();
                    rejection.set(failure);
                });

                assertEquals(0, successes.get());
                assertEquals(1, failures.get());
                assertInstanceOf(org.jooq.exception.DataAccessException.class, rejection.get());
                assertEquals(before, persistentRow(node, environment.namespace, item.getId()));
                assertTrue(memoryOwners.get("temporary").isEmpty());
                assertTrue(codeOwners.get("rejected").isEmpty());
                assertEquals(item.getId(), codeOwners.get("owner").orElseThrow());
                assertTrue(groups.get("rejected").isEmpty());
                assertFalse(redis.contains(item.getId()));
                assertFalse(local.contains(item.getId()));
                assertTrue(holder.isPinnedById(item.getId()));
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
                EngineIntegrationEnvironment.await(Duration.ofSeconds(5L), () -> redis.isExpired(item.getId()));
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
                EngineIntegrationEnvironment.await(Duration.ofSeconds(5L), cache::isShutdown);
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

    private static void expireRedisCopy(final Holder holder, final ExpiringStorage<UUID, Item> redis, final Item item) throws InterruptedException {
        redis.saveWithExpiry(item.getId(), item, 1L);
        EngineIntegrationEnvironment.await(Duration.ofSeconds(3L), () -> redis.isExpired(item.getId()));
        holder.expireRedis(() -> false);

        assertFalse(redis.contains(item.getId()));
    }

    private static Record persistentRow(final Node node, final String table, final UUID id) {
        return node.postgres.getContext().fetchSingle("select *, xmin::text from {0} where id = {1}", DSL.name("public", table), DSL.val(id));
    }

    private static long redisCalls(final Node node, final String command) {
        final String prefix = "cmdstat_%s:calls=".formatted(command);

        return node.redis.getCommands().info("commandstats").lines().filter(line -> line.startsWith(prefix)).mapToLong(line -> Long.parseLong(line.substring(prefix.length(), line.indexOf(',')))).findFirst().orElse(0L);
    }

    public static final class MemoryMutationFields {

        public static final Property<Item, String> MEMORY = MemoryReservationRecoveryTest.Properties.UNIQUE_MEMORY;
        public static final Property<Item, String> GROUP = Properties.GROUP;
        public static final Property<Item, String> CODE = OwnershipFields.CODE;
        public static final Property<Item, Integer> COUNT = Properties.COUNT;
    }

    public static final class MemoryOnlyMutationFields {

        public static final Property<Item, String> MEMORY = MemoryMutationFields.MEMORY;
        public static final Property<Item, String> GROUP = Property.create(Item.class, String.class, "category", Item::getGroup, Item::setGroup, Set.of(PropertyTag.MEMORY, PropertyTag.INDEX_GROUP));
        public static final Property<Item, String> CODE = MemoryMutationFields.CODE;
        public static final Property<Item, Integer> COUNT = MemoryMutationFields.COUNT;
    }

    public static final class OwnershipFields {

        public static final Property<Item, String> CODE = Property.create(Item.class, String.class, "code", Item::getCode, Item::setCode, Set.of(PropertyTag.INDEX_UNIQUE));
    }
}