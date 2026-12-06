package me.trae.foundation.database.engine.integration;

import lombok.RequiredArgsConstructor;
import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.DatabaseEngine;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.ItemHolder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.postgres.storage.PostgresStorage;
import org.jooq.Configuration;
import org.jooq.ConnectionProvider;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

public final class RoundSixPostgresRetryChecks {

    public static void main(final String[] arguments) throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("boundaries", Set.of(Tier.POSTGRES));
            final Node observer = environment.open("observer", Set.of(Tier.POSTGRES));

            try (final DatabaseEngine engine = node.engine; final DatabaseEngine observerEngine = observer.engine) {
                final ItemHolder holder = node.holder(TenantScope.SHARED, CoherenceScope.STANDALONE);
                final Storage<UUID, Item> primary = RoundSixData.store(holder, Tier.POSTGRES);
                final PostgresStorage<?> storage = PostgresStorage.class.cast(primary);
                final Borrows borrows = track(node);
                final UUID id = UUID.randomUUID();
                final AtomicInteger supplierCalls = new AtomicInteger(0);

                borrows.arm(1, "08006");
                assertEquals(1, storage.execute(id, supplierCalls::incrementAndGet));
                assertEquals(2, borrows.count());

                borrows.arm(2, "08006");
                assertEquals("08006", assertThrows(DataAccessException.class, () -> storage.execute(id, supplierCalls::incrementAndGet)).sqlState());
                assertEquals(2, borrows.count());
                assertEquals(1, supplierCalls.get());

                borrows.arm(1, "23505");
                assertEquals("23505", assertThrows(DataAccessException.class, () -> storage.execute(id, supplierCalls::incrementAndGet)).sqlState());
                assertEquals(1, borrows.count());
                assertEquals(1, supplierCalls.get());

                borrows.arm(1, null);
                assertEquals("00000", assertThrows(DataAccessException.class, () -> storage.execute(id, supplierCalls::incrementAndGet)).sqlState());
                assertEquals(1, borrows.count());
                assertEquals(1, supplierCalls.get());

                borrows.reset();
                final Item committed = RunDatabaseBenchmark.item(1);
                final String key = "public:%s::%s".formatted(environment.namespace, committed.getId());
                final DataAccessException lostAcknowledgement = error("08006");

                final DataAccessException failure = assertThrows(DataAccessException.class, () -> storage.execute(committed.getId(), () -> {
                    assertFalse(observer.postgres.getContext().fetchSingle("select pg_try_advisory_lock(hashtextextended(?,0))", key).get(0, Boolean.class));
                    supplierCalls.incrementAndGet();
                    primary.save(committed.getId(), committed);

                    throw lostAcknowledgement;
                }));
                assertSame(lostAcknowledgement, failure);
                assertEquals(1, borrows.count());
                assertEquals(2, supplierCalls.get());
                assertNull(ThreadLocal.class.cast(RoundSixData.field(PostgresStorage.class, storage, "lockedContext")).get());
                assertEquals(1, observer.postgres.getContext().fetchSingle("select count(*) from {0} where id = {1}", DSL.name("public", environment.namespace), DSL.val(committed.getId())).get(0, Integer.class));

                observer.postgres.getContext().connection(connection -> {
                    assertTrue(DSL.using(connection).fetchSingle("select pg_try_advisory_lock(hashtextextended(?,0))", key).get(0, Boolean.class));
                    assertTrue(DSL.using(connection).fetchSingle("select pg_advisory_unlock(hashtextextended(?,0))", key).get(0, Boolean.class));
                });
                System.out.println("Retry boundaries passed: 08 recovery, retry ceiling, unrelated SQLSTATE, committed supplier without replay, advisory-lock and context release");
            }
        }
    }

    static Borrows track(final Node node) {
        final Configuration configuration = node.postgres.getContext().configuration();
        final Borrows borrows = new Borrows(configuration.connectionProvider());

        configuration.set(borrows);

        return borrows;
    }

    private static DataAccessException error(final String state) {
        return new DataAccessException("Injected test SQLSTATE", new SQLException("Injected test SQLSTATE", state));
    }

    @RequiredArgsConstructor
    static final class Borrows implements ConnectionProvider {

        private final ConnectionProvider delegate;

        private int attempts, failures;
        private String state;

        @Override
        public Connection acquire() {
            this.attempts++;

            if (this.failures > 0) {
                this.failures--;

                throw error(this.state);
            }

            return this.delegate.acquire();
        }

        @Override
        public void release(final Connection connection) {
            this.delegate.release(connection);
        }

        void arm(final int failures, final String state) {
            this.attempts = 0;
            this.failures = failures;
            this.state = state;
        }

        void reset() {
            this.arm(0, null);
        }

        int count() {
            return this.attempts;
        }
    }
}