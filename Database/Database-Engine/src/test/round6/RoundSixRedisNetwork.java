package me.trae.foundation.database.engine.integration;

import lombok.AllArgsConstructor;
import lombok.Getter;
import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.ItemHolder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Properties;
import me.trae.foundation.database.redis.RedisSettings;
import me.trae.foundation.database.redis.driver.RedisDriver;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Instant;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

public final class RoundSixRedisNetwork {

    public static void main(final String[] arguments) throws Exception {
        final int delay = Integer.parseInt(arguments[0]);

        assertTrue(delay > 0 && delay <= 100);
        assertNotNull(System.getenv("FOUNDATION_RUN_OWNER"), "Campaign backend marker is required");

        final InetSocketAddress target = new InetSocketAddress("127.0.0.1", Integer.parseInt(System.getenv("FOUNDATION_TEST_REDIS_PORT")));

        try (final LoopbackProxy proxy = new LoopbackProxy(target, delay);
             final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Set<Tier> tiers = Set.of(Tier.REDIS, Tier.POSTGRES);
            final Node node = environment.open("network", tiers, driver -> {
                final RedisSettings settings = driver.getSettings();

                return new RedisDriver(new Settings("127.0.0.1", proxy.listener.getLocalPort(), settings.getUsername(), settings.getPassword(), settings.getDatabase(), settings.getTimeout()));
            });
            final ItemHolder writer = node.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final ItemHolder peer = environment.open("network", tiers).holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final Item item = RunDatabaseBenchmark.item(0);

            EngineIntegrationEnvironment.save(writer, item);

            final long ping = System.nanoTime();

            assertEquals("PONG", node.redis.getCommands().ping());

            final long latency = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - ping);

            assertTrue(latency >= delay, "Proxy did not add the configured latency");

            proxy.blocked.set(true);
            proxy.sockets.forEach(LoopbackProxy::closeSocket);

            final long interrupted = System.nanoTime();

            try {
                assertThrows(RuntimeException.class, () -> node.redis.getCommands().ping());
                assertEquals(0, peer.findById(item.getId(), Tier.POSTGRES).orElseThrow().getCount());
            } finally {
                proxy.blocked.set(false);
            }

            awaitRedis(node);

            EngineIntegrationEnvironment.update(writer, item, value -> {
                value.setCount(1);
                value.setGroup("after-network");
            });

            item.setCount(1);
            item.setGroup("after-network");

            RoundSixData.check(node, writer, environment.namespace, item.getId(), item);

            assertEquals(1, peer.findByProperty(Properties.GROUP, "after-network").orElseThrow().getCount());

            System.out.println("timestamp,backend,delay_ms,observed_ping_ms,disconnect_recovery_ms,outcome");
            System.out.printf("%s,redis,%d,%d,%d,passed%n", Instant.now(), delay, latency, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - interrupted));
        }
    }

    private static void awaitRedis(final Node node) throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15L);

        while (System.nanoTime() < deadline) {
            try {
                assertEquals("PONG", node.redis.getCommands().ping());

                return;
            } catch (final RuntimeException unavailable) {
                Thread.sleep(100L);
            }
        }

        fail("Proxy reconnection deadline elapsed");
    }

    @AllArgsConstructor
    @Getter
    private static final class Settings implements RedisSettings {

        private final String host;
        private final int port;
        private final String username, password;
        private final int database;
        private final long timeout;
    }

    private static final class LoopbackProxy implements AutoCloseable {

        private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
        private final AtomicBoolean blocked = new AtomicBoolean();
        private final ServerSocket listener;
        private final InetSocketAddress target;
        private final int delay;

        private LoopbackProxy(final InetSocketAddress target, final int delay) throws IOException {
            this.target = target;
            this.delay = delay;
            this.listener = new ServerSocket();

            this.listener.bind(new InetSocketAddress("127.0.0.1", 0), 8);
            this.executor.execute(this::accept);
        }

        @Override
        public void close() throws IOException {
            this.blocked.set(true);

            try {
                this.listener.close();
            } finally {
                this.sockets.forEach(LoopbackProxy::closeSocket);
                this.executor.shutdownNow();
                this.executor.close();
            }
        }

        private void accept() {
            while (!this.listener.isClosed()) {
                try {
                    final Socket incoming = this.listener.accept();

                    if (this.blocked.get() || this.sockets.size() >= 12) {
                        closeSocket(incoming);
                        continue;
                    }

                    final Socket outgoing = new Socket();

                    this.sockets.add(incoming);
                    this.sockets.add(outgoing);

                    try {
                        outgoing.connect(this.target, 500);
                        this.executor.execute(() -> this.copy(incoming, outgoing));
                        this.executor.execute(() -> this.copy(outgoing, incoming));
                    } catch (final IOException | RuntimeException error) {
                        this.finish(incoming, outgoing);
                    }
                } catch (final IOException closed) {
                    return;
                }
            }
        }

        private void copy(final Socket source, final Socket destination) {
            try {
                final InputStream input = source.getInputStream();
                final OutputStream output = destination.getOutputStream();
                final byte[] buffer = new byte[8192];

                for (int count; (count = input.read(buffer)) >= 0 && !this.blocked.get(); ) {
                    Thread.sleep(this.delay);
                    output.write(buffer, 0, count);
                    output.flush();
                }
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (final IOException disconnected) {
            } finally {
                this.finish(source, destination);
            }
        }

        private void finish(final Socket first, final Socket second) {
            closeSocket(first);
            closeSocket(second);

            this.sockets.remove(first);
            this.sockets.remove(second);
        }

        private static void closeSocket(final Socket socket) {
            try {
                socket.close();
            } catch (final IOException closed) {
            }
        }
    }
}