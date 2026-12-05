package me.trae.foundation.database.engine.integration;

import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.codec.RedisCodec;
import io.lettuce.core.codec.StringCodec;
import io.lettuce.core.output.IntegerListOutput;
import io.lettuce.core.protocol.CommandArgs;
import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Item;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.ItemHolder;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Properties;

import java.io.IOException;
import java.io.DataOutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

public final class RoundSixFaults {

    private static final Set<Tier> TIERS = Set.of(Tier.LOCAL, Tier.REDIS, Tier.POSTGRES);
    private static final RedisCodec<String, byte[]> WIRE_CODEC = RedisCodec.of(StringCodec.UTF8, ByteArrayCodec.INSTANCE);

    public static void main(final String[] arguments) throws Exception {
        final int cycles = Integer.parseInt(arguments[0]);

        assertTrue(cycles > 0 && cycles <= 30);
        assertNotNull(System.getenv("FOUNDATION_RUN_OWNER"), "Ownership guard is required");

        System.out.println("timestamp,cycle,backend,fault,unavailable_verified,recovery_ms,authoritative_count,redis_count,outcome");

        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open("fault", TIERS);
            final ItemHolder writer = node.holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final ItemHolder reader = environment.open("fault", TIERS).holder(TenantScope.SHARED, CoherenceScope.DISTRIBUTED);
            final Item original = RunDatabaseBenchmark.item(0);

            EngineIntegrationEnvironment.save(writer, original);

            int committed = 0;

            for (int cycle = 1; cycle <= cycles; cycle++) {
                committed = recover(environment, node, writer, reader, original, cycle, committed, true);
                committed = recover(environment, node, writer, reader, original, cycle, committed, false);
            }
        }
    }

    private static int recover(final EngineIntegrationEnvironment environment, final Node node, final ItemHolder writer, final ItemHolder reader, final Item expected, final int cycle, final int count, final boolean redis) throws Exception {
        final String backend = redis ? "redis" : "postgres";
        final String name = System.getenv(redis ? "FOUNDATION_TEST_REDIS_CONTAINER" : "FOUNDATION_TEST_POSTGRES_CONTAINER");
        final int port = Integer.parseInt(System.getenv(redis ? "FOUNDATION_TEST_REDIS_PORT" : "FOUNDATION_TEST_POSTGRES_PORT"));

        assertTrue(name != null && !name.isBlank());

        final long began = System.nanoTime();
        boolean unavailable = false;

        try {
            if (redis) {
                final List<Long> fsynced = node.redis.getCommands().dispatch(() -> "WAITAOF".getBytes(StandardCharsets.US_ASCII), new IntegerListOutput<>(WIRE_CODEC), new CommandArgs<>(WIRE_CODEC).add(1).add(0).add(2200));

                assertEquals(1L, fsynced.getFirst(), "Redis did not acknowledge the requested local AOF fsync");
            }

            command("kill", "--signal", "KILL", "--", name);

            try {
                unavailable = !speaksBackend(port, redis);
            } finally {
                command("start", "--", name);
            }

            assertTrue(unavailable, "Stopped backend loopback listener remained reachable");

            awaitBackend(node, redis);

            expected.setCount(count);

            RoundSixData.check(node, writer, environment.namespace, expected.getId(), expected);

            EngineIntegrationEnvironment.update(writer, expected, item -> {
                item.setCount(item.getCount() + 1);
                item.setGroup("recovered-" + backend);
            });

            expected.setCount(count + 1);
            expected.setGroup("recovered-" + backend);

            RoundSixData.check(node, writer, environment.namespace, expected.getId(), expected);

            assertEquals(count + 1, reader.findByProperty(Properties.CODE, expected.getCode()).orElseThrow().getCount());
            assertEquals(1, reader.findAllByProperty(Properties.GROUP, expected.getGroup()).size());

            System.out.printf("%s,%d,%s,kill-start,true,%d,%d,%d,passed%n", Instant.now(), cycle, backend, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began), count + 1, count + 1);

            return count + 1;
        } catch (final Exception | AssertionError error) {
            System.out.printf("%s,%d,%s,kill-start,%b,%d,,,failed%n", Instant.now(), cycle, backend, unavailable, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began));

            throw error;
        }
    }

    private static boolean speaksBackend(final int port, final boolean redis) {
        try (final Socket connection = new Socket()) {
            connection.connect(new InetSocketAddress("127.0.0.1", port), 500);
            connection.setSoTimeout(750);

            final DataOutputStream output = new DataOutputStream(connection.getOutputStream());

            if (redis) {
                output.write("PING\r\n".getBytes(StandardCharsets.US_ASCII));
            } else {
                output.writeInt(8);
                output.writeInt(80877103);
            }

            output.flush();

            return connection.getInputStream().read() >= 0;
        } catch (final IOException closed) {
            return false;
        }
    }

    private static void awaitBackend(final Node node, final boolean redis) throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20L);

        while (System.nanoTime() < deadline) {
            try {
                if (redis) {
                    assertEquals("PONG", node.redis.getCommands().ping());
                } else {
                    assertEquals(1, node.postgres.getContext().fetchSingle("select 1").get(0, Integer.class));
                }

                return;
            } catch (final RuntimeException unavailable) {
                if (System.nanoTime() >= deadline) {
                    throw unavailable;
                }

                Thread.sleep(150L);
            }
        }

        fail("Backend recovery deadline elapsed");
    }

    private static void command(final String... arguments) throws IOException, InterruptedException {
        final List<String> command = new ArrayList<>();
        final String bash = System.getenv("FOUNDATION_R6_GUARD_BASH");

        if (bash == null) {
            command.add("docker");
        } else {
            command.add(bash);
            command.add(System.getenv("FOUNDATION_R6_GUARD_PATH"));
        }

        command.addAll(List.of(arguments));

        final Process process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).redirectOutput(ProcessBuilder.Redirect.INHERIT).start();

        try {
            assertTrue(process.waitFor(30L, TimeUnit.SECONDS), "Owned backend fault command timed out");
            assertEquals(0, process.exitValue(), "Owned backend fault command failed");
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }
}