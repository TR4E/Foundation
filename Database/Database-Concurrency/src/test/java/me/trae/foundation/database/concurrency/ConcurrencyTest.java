package me.trae.foundation.database.concurrency;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

@Timeout(15)
final class ConcurrencyTest {

    @Test
    void coalescesOverlappingRequestsAndRemovesCompletedOperation() throws Exception {
        final InFlight<String, String> inFlight = new InFlight<>();
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicReference<Thread> followerThread = new AtomicReference<>();

        try (final ExecutorService executor = Executors.newFixedThreadPool(2)) {
            final Future<String> leader = executor.submit(() -> inFlight.execute("key", () -> {
                entered.countDown();
                await(release);

                return "loaded";
            }, 5_000L));

            try {
                await(entered);

                final Future<String> follower = executor.submit(() -> {
                    followerThread.set(Thread.currentThread());

                    return inFlight.execute("key", () -> fail("Overlapping lookup reloaded the key"), 5_000L);
                });

                final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3L);

                assertTrue(waiting(followerThread, deadline));
                assertEquals(1L, inFlight.size());
                assertEquals("independent", inFlight.execute("other", () -> "independent", 0L));

                release.countDown();

                assertEquals("loaded", leader.get(5L, TimeUnit.SECONDS));
                assertEquals("loaded", follower.get(5L, TimeUnit.SECONDS));
                assertEquals(0L, inFlight.size());
                assertEquals("fresh", inFlight.execute("key", () -> "fresh", 0L));
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void followerTimeoutDoesNotCancelLeaderAndFailuresAllowRetry() throws Exception {
        final InFlight<String, String> inFlight = new InFlight<>();
        final IllegalStateException failure = new IllegalStateException("load failed");

        assertSame(failure, assertThrows(IllegalStateException.class, () -> inFlight.execute("key", () -> {
            assertThrows(TimeoutException.class, () -> inFlight.execute("key", () -> fail("Reloaded key"), 0L));
            assertEquals(1L, inFlight.size());

            throw failure;
        }, 0L)));

        assertEquals(0L, inFlight.size());
        assertEquals("retry", inFlight.execute("key", () -> "retry", 0L));
    }

    @Test
    void keyLockBlocksSameKeyAndReleasesAfterFailure() throws Exception {
        final KeyLock<String> keyLock = new KeyLock<>();

        try (final ExecutorService executor = Executors.newSingleThreadExecutor()) {
            assertThrows(IllegalStateException.class, () -> keyLock.execute("held", () -> {
                final Future<String> contender = executor.submit(() -> {
                    assertThrows(TimeoutException.class, () -> keyLock.execute("held", () -> fail("Entered locked key"), 0L));

                    return keyLock.execute("free", () -> "independent", 0L);
                });

                assertEquals("independent", assertDoesNotThrow(() -> contender.get(5L, TimeUnit.SECONDS)));

                throw new IllegalStateException("mutation failed");
            }, 0L));

            assertEquals("reacquired", executor.submit(() -> keyLock.execute("held", () -> "reacquired", 0L)).get(5L, TimeUnit.SECONDS));
        }
    }

    @Test
    void exhaustedBackpressureRejectsWorkAndRestoresPermitAfterFailure() {
        final Backpressure backpressure = new Backpressure(1);

        assertThrows(IllegalArgumentException.class, () -> new Backpressure(0));
        assertThrows(IllegalStateException.class, () -> backpressure.execute(() -> {
            assertEquals(0, backpressure.availablePermits());
            assertThrows(RejectedExecutionException.class, () -> backpressure.execute(() -> fail("Ran without a permit")));

            throw new IllegalStateException("operation failed");
        }));

        assertEquals(1, backpressure.availablePermits());
        assertEquals(8, backpressure.execute(() -> 8));
    }

    private static boolean waiting(final AtomicReference<Thread> thread, final long deadline) {
        while (System.nanoTime() < deadline) {
            final Thread follower = thread.get();

            if (follower != null && follower.getState() == Thread.State.TIMED_WAITING) {
                return true;
            }

            Thread.yield();
        }

        return false;
    }

    private static void await(final CountDownLatch latch) {
        try {
            assertTrue(latch.await(5L, TimeUnit.SECONDS));
        } catch (final InterruptedException exception) {
            Thread.currentThread().interrupt();

            throw new AssertionError(exception);
        }
    }
}