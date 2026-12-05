package me.trae.foundation.database.engine.integration;

import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.ItemHolder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Properties;
import me.trae.foundation.database.redis.storage.RedisStorageProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(60)
final class RoundSixIntegrityTest {

    private static final Set<Tier> DISTRIBUTED = Set.of(Tier.LOCAL, Tier.REDIS, Tier.POSTGRES);
    private static final long SEED = 0x61daba5eL;

    @Test
    void seededCrudMatchesIndependentBackendState() throws ReflectiveOperationException {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("model", DISTRIBUTED);
            final ItemHolder holder = node.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final Item[] model = new Item[12];
            final Random random = new Random(SEED);

            for (int step = 0; step < 160; step++) {
                final int key = random.nextInt(model.length);
                final UUID id = new UUID(0L, key);
                final Item previous = model[key];

                if (previous == null) {
                    final Item item = RunDatabaseBenchmark.item(key);

                    item.setMemory("session-" + key);

                    EngineIntegrationEnvironment.save(holder, item);

                    model[key] = item;
                } else if (random.nextInt(4) == 0) {
                    EngineIntegrationEnvironment.delete(holder, new Item(id));

                    model[key] = null;
                } else {
                    final int count = step + 1;
                    final String code = step % 2 == 0 ? null : "model-" + key;
                    final String group = step % 3 == 0 ? "odd" : "even";
                    final Item target = new Item(id);

                    target.setCount(count);
                    target.setCode(code);
                    target.setGroup(group);
                    target.setMemory(previous.getMemory());

                    EngineIntegrationEnvironment.update(holder, new Item(id), item -> {
                        item.setCode(code);
                        item.setGroup(group);
                        item.setCount(count);
                    });

                    model[key] = target;
                }

                RoundSixData.check(node, holder, environment.namespace, id, model[key]);
            }

            final long expected = java.util.Arrays.stream(model).filter(item -> item != null).count();

            for (final Tier tier : DISTRIBUTED) {
                assertEquals(expected, RoundSixData.store(holder, tier).size());
            }

            for (final String group : List.of("before", "odd", "even")) {
                final long groupSize = java.util.Arrays.stream(model).filter(item -> item != null && group.equals(item.getGroup())).count();

                assertEquals(groupSize, holder.findAllByProperty(Properties.GROUP, group, Tier.REDIS).size());
            }
        }
    }

    @Test
    void renewalsAreRemovedImmediatelyAfterSuccessAndFailure() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("renewal", Set.of(Tier.REDIS));
            final RedisStorageProvider provider = RedisStorageProvider.class.cast(node.engine.getStorageProvider(Tier.REDIS));
            final ScheduledThreadPoolExecutor renewer = ScheduledThreadPoolExecutor.class.cast(RoundSixData.field(RedisStorageProvider.class, null, "RENEWER"));

            assertTrue(renewer.getRemoveOnCancelPolicy());

            final String namespace = environment.namespace;
            final UUID id = new UUID(0L, 1L);
            final ScheduledFuture<?> marker = renewer.schedule(() -> {}, 1L, TimeUnit.HOURS);

            try {
                for (int attempt = 0; attempt < 48; attempt++) {
                    provider.execute(namespace, id, () -> {
                        assertTrue(renewer.getQueue().stream().anyMatch(task -> task != marker && task instanceof final ScheduledFuture<?> future && !future.isCancelled()));

                        return null;
                    });
                    assertTrue(renewer.getQueue().contains(marker));
                    assertFalse(renewer.getQueue().stream().anyMatch(task -> task instanceof final ScheduledFuture<?> future && future.isCancelled()));

                    assertThrows(IllegalStateException.class, () -> provider.execute(namespace, id, () -> {
                        throw new IllegalStateException("injected consumer failure");
                    }));
                    assertFalse(renewer.getQueue().stream().anyMatch(task -> task instanceof final ScheduledFuture<?> future && future.isCancelled()));
                }
            } finally {
                marker.cancel(false);
            }
        }
    }

    @Test
    void concurrentSavesForOneUuidChooseExactlyOneOwner() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment(); final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final Node first = environment.open("same", DISTRIBUTED);
            final ItemHolder left = first.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final ItemHolder right = environment.open("same", DISTRIBUTED).holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final CountDownLatch start = new CountDownLatch(1);
            final List<Future<Boolean>> attempts = new ArrayList<>();

            for (int index = 0; index < 8; index++) {
                final ItemHolder holder = index % 2 == 0 ? left : right;
                final Item item = RunDatabaseBenchmark.item(0);

                item.setCode("contender-" + index);

                attempts.add(executor.submit(() -> {
                    assertTrue(start.await(5L, TimeUnit.SECONDS));

                    final AtomicInteger accepted = new AtomicInteger();
                    final AtomicInteger rejected = new AtomicInteger();

                    holder.save(item, accepted::incrementAndGet, error -> rejected.incrementAndGet());

                    assertEquals(1, accepted.get() + rejected.get());

                    return accepted.get() == 1;
                }));
            }

            start.countDown();

            int winners = 0;
            int owner = -1;

            for (int index = 0; index < attempts.size(); index++) {
                if (attempts.get(index).get(20L, TimeUnit.SECONDS)) {
                    winners++;
                    owner = index;
                }
            }

            assertEquals(1, winners);

            final Item expected = RunDatabaseBenchmark.item(0);

            expected.setCode("contender-" + owner);

            left.findById(expected.getId()).orElseThrow();
            RoundSixData.check(first, left, environment.namespace, expected.getId(), expected);
            assertEquals(1L, RoundSixData.store(left, Tier.REDIS).size());

            for (int index = 0; index < attempts.size(); index++) {
                assertEquals(index == owner, right.findByProperty(Properties.CODE, "contender-" + index, Tier.REDIS).isPresent());
            }
        }
    }

    @Test
    void simultaneousTenantWritesKeepIdenticalIdsAndUniqueKeysSeparate() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment(); final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final Node first = environment.open("north", DISTRIBUTED);
            final Node second = environment.open("south", DISTRIBUTED);
            final ItemHolder north = first.holder(TenantScope.ISOLATED, CoherenceScope.DISTRIBUTED);
            final ItemHolder south = second.holder(TenantScope.ISOLATED, CoherenceScope.DISTRIBUTED);
            final Item northItem = RunDatabaseBenchmark.item(0);
            final Item southItem = RunDatabaseBenchmark.item(0);
            final CountDownLatch start = new CountDownLatch(1);
            final Future<?> left = executor.submit(() -> tenantOperations(north, northItem, start, 11));
            final Future<?> right = executor.submit(() -> tenantOperations(south, southItem, start, 29));

            start.countDown();

            left.get(20L, TimeUnit.SECONDS);
            right.get(20L, TimeUnit.SECONDS);

            final org.jooq.Result<? extends org.jooq.Record> rows = first.postgres.getContext().fetch("select tenant, count from {0} order by count", org.jooq.impl.DSL.name(environment.namespace));

            assertEquals(List.of(11, 29), rows.getValues("count", Integer.class));
            assertEquals(11, RoundSixData.store(north, Tier.REDIS).get(northItem.getId()).orElseThrow().getCount());
            assertEquals(29, RoundSixData.store(south, Tier.REDIS).get(southItem.getId()).orElseThrow().getCount());
            assertEquals(11, north.findByProperty(Properties.CODE, "code-0").orElseThrow().getCount());
            assertEquals(29, south.findByProperty(Properties.CODE, "code-0").orElseThrow().getCount());
        }
    }

    @Test
    void hotKeyAndMissingLookupsDrainAcrossEngines() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment(); final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final Node writerNode = environment.open("shared", DISTRIBUTED);
            final ItemHolder writer = writerNode.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final ItemHolder peer = environment.open("shared", DISTRIBUTED).holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final Item stale = RunDatabaseBenchmark.item(0);
            final UUID missing = new UUID(0L, -1L);
            final AtomicInteger consumers = new AtomicInteger();
            final AtomicInteger callbacks = new AtomicInteger();
            final CountDownLatch start = new CountDownLatch(1);
            final List<Future<?>> work = new ArrayList<>();

            EngineIntegrationEnvironment.save(writer, stale);

            for (int worker = 0; worker < 12; worker++) {
                final ItemHolder holder = worker % 2 == 0 ? writer : peer;

                work.add(executor.submit(() -> {
                    assertTrue(start.await(5L, TimeUnit.SECONDS));

                    for (int operation = 0; operation < 6; operation++) {
                        assertTrue(holder.findById(missing).isEmpty());
                        assertTrue(holder.findByProperty(Properties.CODE, "absent").isEmpty());

                        holder.update(stale, item -> {
                            consumers.incrementAndGet();

                            item.setCount(item.getCount() + 1);
                        }, callbacks::incrementAndGet, error -> fail("update failed", error));
                    }

                    return null;
                }));
            }

            start.countDown();

            for (final Future<?> future : work) {
                future.get(35L, TimeUnit.SECONDS);
            }

            assertEquals(72, consumers.get());
            assertEquals(72, callbacks.get());
            assertEquals(0, stale.getCount());

            final Item expected = RunDatabaseBenchmark.item(0);

            expected.setCount(72);

            writer.findById(stale.getId()).orElseThrow();
            RoundSixData.check(writerNode, writer, environment.namespace, stale.getId(), expected);
            assertEquals(73L, writerNode.postgres.getContext().fetchSingle("select revision from {0}", org.jooq.impl.DSL.name(environment.namespace)).get(0, Long.class));

            for (final ItemHolder holder : List.of(writer, peer)) {
                assertEquals(0, RoundSixData.entries(holder, "inFlight", "operationMap"));
                assertEquals(0, RoundSixData.entries(holder, "keyLock", "lockMap"));
            }
        }
    }

    private static void tenantOperations(final ItemHolder holder, final Item item, final CountDownLatch start, final int count) {
        try {
            assertTrue(start.await(5L, TimeUnit.SECONDS));
        } catch (final InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(error);
        }

        EngineIntegrationEnvironment.save(holder, item);
        EngineIntegrationEnvironment.update(holder, item, entry -> entry.setCount(count));
    }
}