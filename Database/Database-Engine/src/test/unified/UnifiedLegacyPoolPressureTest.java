package me.trae.foundation.database.engine.integration;

import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.ItemHolder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import org.jooq.Record;
import org.jooq.impl.DSL;
import org.jooq.impl.DataSourceConnectionProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static me.trae.foundation.database.engine.integration.RunDatabaseBenchmark.pool;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(25)
final class UnifiedLegacyPoolPressureTest {

    @Test
    void exhaustedPostgresPoolRejectsBeforeMutationAndRecovers() throws SQLException {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("exhaustion", Set.of(Tier.POSTGRES, Tier.REDIS));

            try (node.engine) {
                final ItemHolder holder = node.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
                final Item item = new Item(UUID.randomUUID());
                item.setCode("before");
                item.setCount(10);

                EngineIntegrationEnvironment.save(holder, item);

                final DataSourceConnectionProvider provider = DataSourceConnectionProvider.class.cast(node.postgres.getContext().configuration().connectionProvider());
                final DataSource dataSource = provider.dataSource();
                final List<Throwable> failureList = new ArrayList<>();
                final AtomicInteger callbacks = new AtomicInteger(0);

                try (final Connection first = dataSource.getConnection(); final Connection second = dataSource.getConnection();
                     final Connection third = dataSource.getConnection(); final Connection fourth = dataSource.getConnection()) {
                    assertEquals(4, pool(node).getActiveConnections());

                    holder.update(item, value -> {
                        callbacks.incrementAndGet();
                        value.setCode("after");
                        value.setCount(11);
                    }, () -> fail("Update reported success without a PostgreSQL connection"), failureList::add);
                }

                assertEquals(0, callbacks.get());
                assertEquals(1, failureList.size());
                final SQLTransientConnectionException cause = connectionTimeout(failureList.getFirst());
                assertTrue(cause.getMessage().contains("Connection is not available"), cause::getMessage);
                assertEquals(0, pool(node).getThreadsAwaitingConnection());

                final String indexName = environment.namespace + ":index:code";
                final Storage<String, UUID> unique = node.engine.getStorageProvider(Tier.REDIS).create(indexName, TenantScope.SHARED);
                assertRow(node, environment.namespace, item.getId(), "code:before", 10);
                assertEquals(item.getId(), unique.get("code:before").orElseThrow());
                assertTrue(unique.get("code:after").isEmpty());

                EngineIntegrationEnvironment.update(holder, item, value -> {
                    value.setCode("after");
                    value.setCount(11);
                });

                assertRow(node, environment.namespace, item.getId(), "code:after", 11);
                assertTrue(unique.get("code:before").isEmpty());
                assertEquals(item.getId(), unique.get("code:after").orElseThrow());
                System.out.printf("pool_pressure,%s,mutation_consumers=%d,failure_callbacks=%d,retry=committed%n", cause.getClass().getSimpleName(), callbacks.get(), failureList.size());
            }
        }
    }

    private static SQLTransientConnectionException connectionTimeout(final Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof final SQLTransientConnectionException timeout) {
                return timeout;
            }
        }

        return fail("Expected rejection from connection acquisition", failure);
    }

    private static void assertRow(final Node node, final String table, final UUID id, final String code, final int count) {
        final Record row = node.postgres.getContext().fetchSingle("select code, count from {0} where id = {1}", DSL.name("public", table), DSL.val(id));

        assertEquals(code, row.get("code", String.class));
        assertEquals(count, row.get("count", Integer.class));
    }
}