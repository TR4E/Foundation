package me.trae.foundation.database.deep;

import me.trae.foundation.database.api.exception.ConnectionException;
import me.trae.foundation.database.api.exception.SchemaException;
import me.trae.foundation.database.api.storage.VersionedEntity;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.redis.storage.RedisEntityStorage;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

public final class PostgresFirstTest extends RuntimeFixture {

    private static final Duration TTL = Duration.ofSeconds(3);

    @Test
    void updateWaitsForPostgresThenUpdatesTheSameHeldObjectsAndRedis() throws Exception {
        try (
                final Node firstNode = new Node(AllBean.class, TTL);
                final Node secondNode = new Node(AllBean.class, TTL);
                final ExecutorService executorService = Executors.newSingleThreadExecutor();
                final Connection connection = DriverManager.getConnection(
                        "jdbc:postgresql://%s:%s/deep".formatted(POSTGRES.getHost(), POSTGRES.getMappedPort(5432)),
                        "deep",
                        "deep"
                )
        ) {
            secondNode.getItemHolder().getRefresher().stop();

            final UUID id = prepare(firstNode, secondNode);
            final Item localItem = firstNode.getItemHolder().get(id).orElseThrow();
            final Item remoteItem = secondNode.getItemHolder().get(id).orElseThrow();

            connection.setAutoCommit(false);

            final AtomicInteger success = new AtomicInteger();
            final AtomicInteger error = new AtomicInteger();
            final Future<?> updateFuture;

            try (final PreparedStatement preparedStatement = connection.prepareStatement("select id from deep_items where id = ? for update")) {
                preparedStatement.setObject(1, id);
                preparedStatement.execute();

                updateFuture = executorService.submit(() -> firstNode.getItemHolder().update(
                        localItem,
                        ItemProperty.VALUE,
                        "committed",
                        success::incrementAndGet,
                        error::incrementAndGet
                ));

                await(() -> Boolean.TRUE.equals(firstNode.getPostgresDriver().getDslContext().fetchValue("""
                        select exists (select 1 from pg_stat_activity where wait_event_type = 'Lock' and query like 'update %deep_items%')
                        """)));

                assertFalse(updateFuture.isDone());
                assertEquals("initial", localItem.getValue());
                assertEquals("initial", remoteItem.getValue());
                assertEquals("initial", firstNode.getRedisDriver().getCommands().hget(cachePath(id), "value"));
                assertEquals(0, success.get());
            } finally {
                connection.rollback();
            }

            updateFuture.get(8L, TimeUnit.SECONDS);

            assertEquals(1, success.get());
            assertEquals(0, error.get());
            assertEquals("committed", firstNode.getItemRepository().findById(id).orElseThrow().getValue());
            assertEquals("committed", localItem.getValue());
            assertEquals("committed", firstNode.getRedisDriver().getCommands().hget(cachePath(id), "value"));
            await(() -> "committed".equals(remoteItem.getValue()));
            assertSame(remoteItem, secondNode.getItemHolder().get(id).orElseThrow());
            assertTrue(firstNode.getCoreDatabase().getBatchQueue().keys().isEmpty());
        }
    }

    @Test
    void ordinaryWritesAndReadsRespectRedisAndPostgresSelection() {
        try (final Node writerNode = new Node(RedisBean.class, TTL);
             final Node readerNode = new Node(RedisReadBean.class, TTL);
             final Node localNode = new Node(LocalBean.class, TTL)) {
            final Item item = writerNode.seed();
            final UUID id = item.getId();
            assertTrue(readerNode.getItemHolder().get(id, Set.of(Tier.POSTGRES)).isEmpty());
            assertTrue(readerNode.getItemHolder().get(id).isEmpty());

            localNode.getItemHolder().update(item, ItemProperty.VALUE, "no-redis");
            assertEquals("no-redis", localNode.getItemRepository().findById(id).orElseThrow().getValue());
            assertTrue(readerNode.getItemHolder().get(id).isEmpty());

            writerNode.getItemHolder().update(item, ItemProperty.VALUE, "shared");
            final Item sharedItem = readerNode.getItemHolder().get(id).orElseThrow();
            assertEquals("shared", sharedItem.getValue());
            assertFalse(writerNode.getItemHolder().holds(id));
            assertThrows(SchemaException.class, () -> readerNode.getItemHolder().update(sharedItem, ItemProperty.VALUE, "rejected"));
            assertEquals("shared", readerNode.getItemHolder().get(id).orElseThrow().getValue());
        }
    }

    @Test
    void rejectedWriteLeavesBothHoldersAndRedisUnchanged() {
        try (final Node firstNode = new Node(AllBean.class, TTL, true); final Node secondNode = new Node(AllBean.class, TTL, true)) {
            final UUID id = prepare(firstNode, secondNode);
            final Item item = firstNode.getItemHolder().get(id).orElseThrow();
            final AtomicInteger error = new AtomicInteger();

            firstNode.getPostgresDriver().getDslContext().execute("alter table deep_items add constraint reject_value check (value <> 'rejected')");

            try {
                firstNode.getItemHolder().update(
                        item,
                        ItemProperty.VALUE,
                        "rejected",
                        () -> fail("A rejected write reported success"),
                        error::incrementAndGet
                );
            } finally {
                firstNode.getPostgresDriver().getDslContext().execute("alter table deep_items drop constraint reject_value");
            }

            assertEquals(1, error.get());
            assertEquals("initial", item.getValue());
            assertEquals("initial", secondNode.getItemHolder().get(id).orElseThrow().getValue());
            assertEquals("initial", firstNode.getRedisDriver().getCommands().hget(cachePath(id), "value"));
            assertEquals("initial", firstNode.getItemRepository().findById(id).orElseThrow().getValue());
            assertTrue(firstNode.getCoreDatabase().getBatchQueue().keys().isEmpty());
        }
    }

    @Test
    void disconnectedPostgresDoesNotApplyOrReplayOrdinaryWrites() {
        try (final Node firstNode = new Node(AllBean.class, TTL, true); final Node secondNode = new Node(AllBean.class, TTL, true)) {
            final UUID id = prepare(firstNode, secondNode);
            final Item item = firstNode.getItemHolder().get(id).orElseThrow();
            final Item unsavedItem = new Item(UUID.randomUUID());
            final AtomicInteger error = new AtomicInteger();

            firstNode.getPostgresDriver().disconnect();

            try {
                assertThrows(ConnectionException.class, () -> firstNode.getItemHolder().save(unsavedItem));
                assertThrows(ConnectionException.class, () -> firstNode.getItemHolder().delete(item));
                firstNode.getItemHolder().update(
                        item,
                        ItemProperty.VALUE,
                        "offline",
                        () -> fail("An offline write reported success"),
                        error::incrementAndGet
                );

                assertEquals(1, error.get());
                assertEquals("initial", item.getValue());
                assertSame(item, firstNode.getItemHolder().get(id).orElseThrow());
                assertEquals(0L, firstNode.getRedisDriver().getCommands().exists(cachePath(unsavedItem.getId())));
                assertEquals("initial", firstNode.getRedisDriver().getCommands().hget(cachePath(id), "value"));
                assertEquals("initial", secondNode.getRedisDriver().getCommands().hget(cachePath(id), "value"));
                assertTrue(firstNode.getCoreDatabase().getBatchQueue().keys().isEmpty());
            } finally {
                firstNode.getPostgresDriver().connect();
            }

            assertEquals("initial", firstNode.getItemRepository().findById(id).orElseThrow().getValue());
            assertTrue(firstNode.getItemRepository().findById(unsavedItem.getId()).isEmpty());

            firstNode.getItemHolder().update(item, ItemProperty.VALUE, "online");

            assertEquals("online", firstNode.getItemRepository().findById(id).orElseThrow().getValue());
            assertEquals("online", item.getValue());
        }
    }

    @Test
    void redisFailureKeepsTheCommitAndOtherHoldersRecover() throws Exception {
        try (final Node firstNode = new Node(AllBean.class, TTL, true); final Node secondNode = new Node(AllBean.class, TTL, true)) {
            final UUID id = prepare(firstNode, secondNode);
            final Item localItem = firstNode.getItemHolder().get(id).orElseThrow();
            final Item remoteItem = secondNode.getItemHolder().get(id).orElseThrow();
            final AtomicInteger success = new AtomicInteger();

            firstNode.getRedisDriver().disconnect();

            firstNode.getItemHolder().update(
                    localItem,
                    ItemProperty.VALUE,
                    "committed",
                    success::incrementAndGet,
                    () -> fail("Redis failure rejected a PostgreSQL commit")
            );

            assertEquals(1, success.get());
            assertEquals("committed", localItem.getValue());
            assertEquals("committed", firstNode.getItemRepository().findById(id).orElseThrow().getValue());
            await(() -> "committed".equals(remoteItem.getValue()));
            await(() -> secondNode.getRedisDriver().getCommands().exists(cachePath(id)) == 0L);

            assertEquals("committed", secondNode.getItemHolder().get(id, Set.of(Tier.POSTGRES, Tier.REDIS)).orElseThrow().getValue());
            assertEquals("committed", secondNode.getRedisDriver().getCommands().hget(cachePath(id), "value"));
        }
    }

    @Test
    void delayedProjectionCannotOverwriteANewerCommitOrResurrectADelete() throws Exception {
        try (
                final Node firstNode = new Node(AllBean.class, TTL, true);
                final Node secondNode = new Node(AllBean.class, TTL, true);
                final ExecutorService executorService = Executors.newSingleThreadExecutor()
        ) {
            final UUID id = prepare(firstNode, secondNode);
            final Item item = secondNode.getItemHolder().get(id).orElseThrow();
            final RedisEntityStorage<Item> storage = (RedisEntityStorage<Item>) firstNode.getItemHolder().getContext().getStorageMap().get(Tier.REDIS);
            final Optional<VersionedEntity<Item>> stale = firstNode.getItemRepository().snapshot(id);
            final CountDownLatch claimed = new CountDownLatch(1);
            final CountDownLatch resume = new CountDownLatch(1);

            final Future<?> projectionFuture = executorService.submit(() -> storage.replicate(id, () -> {
                claimed.countDown();

                try {
                    assertTrue(resume.await(8L, TimeUnit.SECONDS));
                } catch (final InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(exception);
                }

                return stale;
            }));

            try {
                assertTrue(claimed.await(8L, TimeUnit.SECONDS));

                secondNode.getItemHolder().update(item, ItemProperty.VALUE, "newer");
                assertEquals("newer", secondNode.getRedisDriver().getCommands().hget(cachePath(id), "value"));

                secondNode.getItemHolder().delete(item);
                assertTrue(secondNode.getItemRepository().findById(id).isEmpty());
            } finally {
                resume.countDown();
            }

            projectionFuture.get(8L, TimeUnit.SECONDS);

            assertEquals(0L, secondNode.getRedisDriver().getCommands().exists(cachePath(id)));
            await(() -> !firstNode.getItemHolder().holds(id));
        }
    }

    private static UUID prepare(final Node firstNode, final Node secondNode) {
        final Item item = firstNode.seed();
        firstNode.getItemHolder().save(item);
        firstNode.getItemHolder().hold(item.getId());
        secondNode.getItemHolder().hold(item.getId());

        return item.getId();
    }

    private static String cachePath(final UUID id) {
        return "deep_items:committed:%s".formatted(id);
    }
}
