package me.trae.foundation.database.engine.integration;

import lombok.Getter;
import lombok.RequiredArgsConstructor;
import me.trae.foundation.database.api.cache.LocalCachePolicy;
import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.storage.ExpiringStorage;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.engine.DatabaseEngine;
import me.trae.foundation.database.engine.holder.EntityHolder;
import me.trae.foundation.database.engine.integration.CacheFixture.Holder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

final class CacheSchedulerTest {

    @Test
    void oneFailedHolderDoesNotSkipTheNextHolderInTheExpirationPass() throws Exception {
        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("scheduler-isolation", CacheFixture.ALL);
            try (final DatabaseEngine engine = node.engine) {
                final Holder first = CacheFixture.open(environment, node, LocalCachePolicy.AUTOMATIC, CacheFixture.SHORT, CacheFixture.SHORT);
                final OtherHolder other = new OtherHolder(node, environment.namespace);
                engine.registerHolder(other);
                final AtomicInteger calls = new AtomicInteger(0);
                final CountDownLatch next = new CountDownLatch(1);

                inject(first, calls, next);
                inject(other, calls, next);

                assertTrue(next.await(16L, TimeUnit.SECONDS), "The expiration pass skipped its next Holder");
                assertEquals(2, calls.get());
                assertFalse(CacheFixture.scheduler(engine, "bufferedMutationScheduler").isShutdown());
            }
        }
    }

    private static void inject(final EntityHolder<?> holder, final AtomicInteger calls, final CountDownLatch next) throws Exception {
        final Field field = EntityHolder.class.getDeclaredField("expiringRedis");
        field.setAccessible(true);
        final Object delegate = field.get(holder);
        assertInstanceOf(ExpiringStorage.class, delegate);

        field.set(holder, Proxy.newProxyInstance(ExpiringStorage.class.getClassLoader(), new Class<?>[]{ExpiringStorage.class}, (_, method, arguments) -> {
            try {
                if (method.getName().equals("findExpired") && calls.incrementAndGet() == 1) {
                    throw new IllegalStateException("test: one Holder failed during expiration");
                }
                final Object result = method.invoke(delegate, arguments);

                if (method.getName().equals("findExpired")) {
                    next.countDown();
                }
                return result;
            } catch (final InvocationTargetException exception) {
                throw exception.getCause();
            }
        }));
    }

    @RequiredArgsConstructor
    @Getter
    public static final class Other implements Entity {

        private final UUID id;
    }

    public static final class OtherFields {

    }

    private static final class OtherHolder extends EntityHolder<Other> {

        private OtherHolder(final Node node, final String namespace) {
            super(node.engine, Other.class, OtherFields.class, namespace + "_other", namespace, node.tiers, TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
        }
    }
}