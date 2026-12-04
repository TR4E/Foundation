package me.trae.foundation.database.local.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(15)
final class LocalGroupRaceTest {

    @Test
    void concurrentLastMemberRemovalDoesNotDropNewGroupMember() throws Exception {
        final LocalIndexStorage storage = new LocalIndexStorage();
        final UUID previous = UUID.randomUUID();
        final UUID replacement = UUID.randomUUID();

        try (final ExecutorService executor = Executors.newFixedThreadPool(2)) {
            for (int iteration = 0; iteration < 256; iteration++) {
                final int group = iteration;
                final CountDownLatch start = new CountDownLatch(1);

                storage.add(group, previous);

                final Future<?> remove = executor.submit(() -> {
                    assertTrue(start.await(2L, TimeUnit.SECONDS));

                    storage.remove(group, previous);

                    return null;
                });
                final Future<?> add = executor.submit(() -> {
                    assertTrue(start.await(2L, TimeUnit.SECONDS));

                    storage.add(group, replacement);

                    return null;
                });

                start.countDown();

                remove.get(3L, TimeUnit.SECONDS);
                add.get(3L, TimeUnit.SECONDS);

                assertEquals(Set.of(replacement), storage.get(group));

                storage.remove(group, replacement);

                assertTrue(storage.get(group).isEmpty());
            }
        }
    }
}