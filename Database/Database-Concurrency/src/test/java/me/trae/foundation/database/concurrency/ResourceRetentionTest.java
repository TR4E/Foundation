package me.trae.foundation.database.concurrency;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.lang.reflect.Field;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(20)
final class ResourceRetentionTest {

    @Test
    void completedAndFailedOperationsReleasePerKeyEntries() throws Exception {
        final InFlight<Integer, Integer> inFlight = new InFlight<>();
        final KeyLock<Integer> keyLock = new KeyLock<>();

        try (final ExecutorService executor = Executors.newFixedThreadPool(8)) {
            final int keyCount = 10_000;
            final int workers = 8;

            for (final Future<Void> future : IntStream.range(0, workers).mapToObj(worker -> executor.<Void>submit(() -> {
                for (int key = worker; key < keyCount; key += workers) {
                    final int value = key;

                    if (key % 2 == 0) {
                        assertEquals(value, keyLock.execute(key, () -> uncheckedLookup(inFlight, value, false), 1_000L));
                    } else {
                        assertThrows(IllegalStateException.class, () -> keyLock.execute(value, () -> uncheckedLookup(inFlight, value, true), 1_000L));
                    }
                }

                return null;
            })).toList()) {
                future.get(10L, TimeUnit.SECONDS);
            }
        }

        assertEquals(0L, inFlight.size());

        final Field entries = KeyLock.class.getDeclaredField("lockMap");

        entries.setAccessible(true);

        assertTrue(Map.class.cast(entries.get(keyLock)).isEmpty());
    }

    private static int uncheckedLookup(final InFlight<Integer, Integer> inFlight, final int key, final boolean fail) {
        try {
            return inFlight.execute(key, () -> {
                if (fail) {
                    throw new IllegalStateException("operation failed");
                }

                return key;
            }, 1_000L);
        } catch (final InterruptedException exception) {
            Thread.currentThread().interrupt();

            throw new AssertionError(exception);
        } catch (final TimeoutException exception) {
            throw new AssertionError(exception);
        }
    }
}