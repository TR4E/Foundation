package me.trae.foundation.database.engine.integration;

import io.lettuce.core.KillArgs;
import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.holder.EntityHolder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.engine.integration.NumericalFixture.Counter;
import me.trae.foundation.database.engine.integration.NumericalFixture.Counters;
import me.trae.foundation.database.engine.integration.NumericalFixture.Properties;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ConcurrentModificationException;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;

import static me.trae.foundation.database.engine.integration.NumericalFixture.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(45)
final class NumericalBackendTest {

    @Test
    void killedConnectionRecoversAndFlushesOnlyOnce() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node writer = environment.open(TENANT, DISTRIBUTED);
            final Node observer = environment.open(TENANT, DISTRIBUTED);
            final Counters holder = new Counters(writer, environment.namespace, TenantScope.SHARED, CoherenceScope.DISTRIBUTED);

            try {
                scheduler(writer.engine).shutdown();
                final Counter item = item();
                save(holder, item);

                final long client = writer.redis.getCommands().clientId();
                assertEquals(1L, observer.redis.getCommands().clientKill(new KillArgs().id(client)));

                final Integer connection = writer.postgres.getContext().fetchSingle("select pg_backend_pid()").get(0, Integer.class);
                assertTrue(observer.postgres.getContext().fetchSingle("select pg_terminate_backend(?, 3000)", connection).get(0, Boolean.class));
                assertNotEquals(client, writer.redis.getCommands().clientId());

                holder.incrementBuffered(item, Properties.COUNT, 11);
                holder.flushBufferedMutations();

                if (holder.getFailedBufferedMutations().containsKey(item.getId())) {
                    assertEquals(10L, count(observer, holder, item), "The failed drain must be verified before replay");
                    assertEquals(1L, row(observer, holder, item.getId()).get("revision", Long.class));
                    holder.resolveBufferedMutationFailure(item.getId(), false);
                    holder.flushBufferedMutations();
                }

                assertFalse(holder.hasBufferedMutations());
                assertEquals(21L, count(observer, holder, item));
                assertEquals(21, direct(holder, Tier.REDIS, item).getCount());
                assertEquals(2L, row(observer, holder, item.getId()).get("revision", Long.class));
            } finally {
                holder.getFailedBufferedMutations().keySet().forEach(id -> holder.resolveBufferedMutationFailure(id, true));
                writer.engine.close();
                observer.engine.close();
            }
        }
    }

    @Test
    void expiredLeaseAndRevisionConflictRetainOnlyUncommittedDeltas() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node writer = environment.open(TENANT, DISTRIBUTED);
            final Node observer = environment.open(TENANT, DISTRIBUTED);
            final Counters holder = new Counters(writer, environment.namespace, TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final Field publisher = field(EntityHolder.class, "publisher");
            final Object original = publisher.get(holder);
            final Counter item = item();

            try {
                scheduler(writer.engine).shutdown();
                save(holder, item);

                final String lock = "%s:lock:%s".formatted(environment.namespace, item.getId());
                assertTrue(observer.redis.getCommands().setnx(lock, "foreign".getBytes(StandardCharsets.UTF_8)));
                holder.incrementBuffered(item, Properties.COUNT, 2);
                holder.flushBufferedMutations();

                assertTrue(holder.getFailedBufferedMutations().get(item.getId()).cause().getMessage().contains("acquisition timed out"));
                assertEquals(10L, count(observer, holder, item));
                assertEquals(1L, observer.redis.getCommands().del(lock));
                holder.resolveBufferedMutationFailure(item.getId(), false);

                final AtomicBoolean expire = new AtomicBoolean(true);
                publisher.set(holder, (BiConsumer<UUID, Boolean>) (_, _) -> {
                    if (expire.getAndSet(false)) {
                        assertTrue(observer.redis.getCommands().pexpireat(lock, 1L));
                    }
                });
                holder.flushBufferedMutations();

                assertTrue(holder.getFailedBufferedMutations().get(item.getId()).cause().getMessage().contains("lease lost"));
                assertEquals(10L, count(observer, holder, item));
                holder.resolveBufferedMutationFailure(item.getId(), false);

                final AtomicBoolean conflict = new AtomicBoolean(true);
                publisher.set(holder, (BiConsumer<UUID, Boolean>) (id, _) -> {
                    if (conflict.getAndSet(false)) {
                        assertEquals(1, observer.postgres.getContext().execute("update {0} set marker = 'external', revision = revision + 1 where id = {1}", table(holder), DSL.val(id)));
                    }
                });
                holder.flushBufferedMutations();

                assertInstanceOf(ConcurrentModificationException.class, holder.getFailedBufferedMutations().get(item.getId()).cause());
                assertEquals(10L, count(observer, holder, item));
                holder.resolveBufferedMutationFailure(item.getId(), false);
                publisher.set(holder, original);
                holder.flushBufferedMutations();

                assertEquals(12L, count(observer, holder, item));
                assertEquals(12, direct(holder, Tier.REDIS, item).getCount());
                assertEquals("external", row(observer, holder, item.getId()).get("marker", String.class));
                assertFalse(holder.hasBufferedMutations());
            } finally {
                publisher.set(holder, original);
                holder.getFailedBufferedMutations().keySet().forEach(id -> holder.resolveBufferedMutationFailure(id, true));
                writer.engine.close();
                observer.engine.close();
            }
        }
    }
}