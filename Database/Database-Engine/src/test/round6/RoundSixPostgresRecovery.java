package me.trae.foundation.database.engine.integration;

import com.zaxxer.hikari.HikariPoolMXBean;
import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.storage.IndexStorage;
import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.DatabaseEngine;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.ItemHolder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Properties;
import me.trae.foundation.database.postgres.storage.PostgresStorage;
import org.jooq.impl.DSL;

import java.sql.Connection;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

public final class RoundSixPostgresRecovery {

    private static final Set<Tier> TIERS = Set.of(Tier.LOCAL, Tier.REDIS, Tier.POSTGRES);

    public static void main(final String[] arguments) throws Exception {
        final int cycles = Integer.parseInt(arguments[0]);

        assertTrue(cycles > 0 && cycles <= 100);
        assertNotNull(System.getenv("FOUNDATION_RUN_OWNER"), "Ownership guard is required");

        final String container = System.getenv("FOUNDATION_TEST_POSTGRES_CONTAINER");
        final int port = Integer.parseInt(System.getenv("FOUNDATION_TEST_POSTGRES_PORT"));

        assertNotNull(container);

        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node writerNode = environment.open("writer", TIERS);
            final Node readerNode = environment.open("reader", TIERS);
            final Node observer = environment.open("observer", Set.of(Tier.POSTGRES));

            try (final DatabaseEngine writerEngine = writerNode.engine; final DatabaseEngine readerEngine = readerNode.engine; final DatabaseEngine observerEngine = observer.engine) {
                final ItemHolder writer = writerNode.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
                final ItemHolder reader = readerNode.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
                final Item item = RunDatabaseBenchmark.item(0);
                final Storage<String, UUID> unique = writerEngine.getStorageProvider(Tier.REDIS).create("%s:index:code".formatted(environment.namespace), TenantScope.SHARED);
                final IndexStorage group = writerEngine.getStorageProvider(Tier.REDIS).createIndex("%s:index:category".formatted(environment.namespace), TenantScope.SHARED);
                final HikariPoolMXBean writerPool = RunDatabaseBenchmark.pool(writerNode);
                final HikariPoolMXBean readerPool = RunDatabaseBenchmark.pool(readerNode);
                final RoundSixPostgresRetryChecks.Borrows writerBorrows = RoundSixPostgresRetryChecks.track(writerNode);
                final RoundSixPostgresRetryChecks.Borrows readerBorrows = RoundSixPostgresRetryChecks.track(readerNode);

                EngineIntegrationEnvironment.save(writer, item);
                assertEquals(item.getId(), reader.findById(item.getId()).orElseThrow().getId());
                assertIndexes(writer, item);

                final long revision = revision(observer, environment.namespace, item.getId());
                System.out.println("cycle,reader_borrows,writer_borrows,reader_ms,writer_ms,committed_count,revision");

                for (int cycle = 1; cycle <= cycles; cycle++) {
                    final int expectedCount = cycle;
                    final String oldCode = item.getCode();
                    final String oldGroup = item.getGroup();
                    final String newCode = "recovered-code-%d".formatted(cycle);
                    final String newGroup = "recovered-group-%d".formatted(cycle);
                    final String oldPostmaster = postmaster(observer);

                    try (final Connection staleWriter = writerBorrows.acquire(); final Connection staleReader = readerBorrows.acquire()) {
                        RoundSixFaults.command("kill", "--signal", "KILL", "--", container);

                        try {
                            assertFalse(RoundSixFaults.speaksBackend(port, false), "PostgreSQL remained reachable after SIGKILL");
                        } finally {
                            RoundSixFaults.command("start", "--", container);
                        }

                        RoundSixFaults.awaitBackend(observer, false);
                        assertNotEquals(oldPostmaster, postmaster(observer));

                        final long readStarted = System.nanoTime();

                        staleReader.close();
                        readerBorrows.reset();
                        assertEquals(expectedCount - 1, reader.findByProperty(Properties.CODE, oldCode, Set.of(Tier.REDIS)).orElseThrow().getCount());
                        assertEquals(2, readerBorrows.count(), "First reader lookup must recover through one retry");

                        final long readMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - readStarted);
                        final AtomicInteger supplierCalls = new AtomicInteger(0);
                        final AtomicInteger successes = new AtomicInteger(0);
                        final long writeStarted = System.nanoTime();

                        staleWriter.close();
                        writerBorrows.reset();
                        writer.update(item, working -> {
                            supplierCalls.incrementAndGet();
                            working.setCount(working.getCount() + 1);
                            working.setCode(newCode);
                            working.setGroup(newGroup);
                        }, successes::incrementAndGet, error -> fail("First writer update after restart failed", error));
                        assertEquals(2, writerBorrows.count(), "First writer update must recover through one retry");
                        assertEquals(1, supplierCalls.get());
                        assertEquals(1, successes.get());

                        final long writeMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - writeStarted);

                        item.setCount(expectedCount);
                        item.setCode(newCode);
                        item.setGroup(newGroup);

                        RoundSixData.check(writerNode, writer, environment.namespace, item.getId(), item);
                        assertEquals(revision + cycle, revision(observer, environment.namespace, item.getId()));
                        assertEquals(item.getId(), unique.get("code:" + newCode).orElseThrow());
                        assertTrue(unique.get("code:" + oldCode).isEmpty());
                        assertEquals(Set.of(item.getId()), group.get(newGroup));
                        assertTrue(group.get(oldGroup).isEmpty());
                        assertIndexes(writer, item);

                        assertEquals(item.getId(), reader.findByProperty(Properties.CODE, newCode).orElseThrow().getId());
                        assertTrue(reader.findByProperty(Properties.CODE, oldCode).isEmpty());
                        assertEquals(1, reader.findAllByProperty(Properties.GROUP, newGroup).size());
                        assertTrue(reader.findAllByProperty(Properties.GROUP, oldGroup).isEmpty());
                        assertEquals(expectedCount, reader.findById(item.getId()).orElseThrow().getCount());
                        assertEquals(expectedCount, reader.findById(item.getId(), Tier.LOCAL).orElseThrow().getCount());

                        assertEquals(0, writerPool.getActiveConnections());
                        assertEquals(0, readerPool.getActiveConnections());
                        assertNull(ThreadLocal.class.cast(RoundSixData.field(PostgresStorage.class, RoundSixData.store(writer, Tier.POSTGRES), "lockedContext")).get());
                        assertNull(ThreadLocal.class.cast(RoundSixData.field(PostgresStorage.class, RoundSixData.store(reader, Tier.POSTGRES), "lockedContext")).get());
                        assertEquals(0, observer.postgres.getContext().fetchSingle("select count(*) from pg_locks where locktype = 'advisory'").get(0, Integer.class));

                        System.out.printf("%d,2,2,%d,%d,%d,%d%n", cycle, readMillis, writeMillis, expectedCount, revision + cycle);
                    }
                }

                EngineIntegrationEnvironment.delete(writer, item);
                RoundSixData.check(writerNode, writer, environment.namespace, item.getId(), null);
                assertTrue(unique.get("code:" + item.getCode()).isEmpty());
                assertTrue(group.get(item.getGroup()).isEmpty());
                assertTrue(reader.findById(item.getId()).isEmpty());
                assertTrue(reader.findByProperty(Properties.CODE, item.getCode()).isEmpty());
                assertTrue(reader.findAllByProperty(Properties.GROUP, item.getGroup()).isEmpty());
            }
        }
    }

    private static void assertIndexes(final ItemHolder holder, final Item entity) {
        for (final Tier tier : TIERS) {
            final Set<Tier> tiers = Set.of(tier);

            assertEquals(entity.getId(), holder.findById(entity.getId(), tiers).orElseThrow().getId());
            assertEquals(entity.getId(), holder.findByProperty(Properties.CODE, entity.getCode(), tiers).orElseThrow().getId());
            assertEquals(Set.of(entity.getId()), holder.findAllByProperty(Properties.GROUP, entity.getGroup(), tiers).stream().map(Item::getId).collect(Collectors.toSet()));
        }
    }

    private static String postmaster(final Node node) {
        return node.postgres.getContext().fetchSingle("select pg_postmaster_start_time()::text").get(0, String.class);
    }

    private static long revision(final Node node, final String table, final UUID id) {
        return node.postgres.getContext().fetchSingle("select revision from {0} where id = {1}", DSL.name("public", table), DSL.val(id)).get(0, Long.class);
    }
}