package me.trae.foundation.database.engine.integration;

import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.codec.RedisCodec;
import io.lettuce.core.codec.StringCodec;
import io.lettuce.core.output.IntegerListOutput;
import io.lettuce.core.protocol.CommandArgs;
import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.integration.EngineIntegrationEnvironment.Node;
import me.trae.foundation.database.engine.integration.NumericalFixture.Counter;
import me.trae.foundation.database.engine.integration.NumericalFixture.Counters;
import me.trae.foundation.database.engine.integration.NumericalFixture.Properties;

import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static me.trae.foundation.database.engine.integration.NumericalFixture.*;
import static org.junit.jupiter.api.Assertions.*;

public final class NumericalOutages {

    public static void main(final String[] arguments) throws Exception {
        assertNotNull(System.getenv("FOUNDATION_RUN_OWNER"), "Ownership marker is required");
        System.out.println("backend,offline_protocol_verified,retained_delta,post_recovery_pg,post_recovery_redis,elapsed_ms,result");

        try (final EngineIntegrationEnvironment environment = new EngineIntegrationEnvironment()) {
            final Node node = environment.open(TENANT, DISTRIBUTED);
            final Counters holder = new Counters(node, environment.namespace, TenantScope.SHARED, CoherenceScope.DISTRIBUTED);

            try {
                scheduler(node.engine).shutdown();
                final Counter item = item();
                save(holder, item);
                outage(node, holder, item, true, 10L);
                outage(node, holder, item, false, 13L);
            } finally {
                holder.getFailedBufferedMutations().keySet().forEach(id -> holder.resolveBufferedMutationFailure(id, true));
                node.engine.close();
            }
        }
    }

    private static void outage(final Node node, final Counters holder, final Counter item, final boolean redis, final long expected) throws Exception {
        final String backend = redis ? "redis" : "postgres";
        final String name = System.getenv("FOUNDATION_TEST_" + (redis ? "REDIS" : "POSTGRES") + "_CONTAINER");
        final String id = System.getenv(redis ? "FOUNDATION_RUN_REDIS_ID" : "FOUNDATION_RUN_PG_ID");
        final String owner = System.getenv("FOUNDATION_RUN_OWNER");
        final int internal = redis ? 6379 : 5432;
        final int port = Integer.parseInt(System.getenv("FOUNDATION_TEST_" + (redis ? "REDIS" : "POSTGRES") + "_PORT"));
        final String bind = "127.0.0.1:" + port;
        final String docker = System.getenv().getOrDefault("FOUNDATION_RUN_DOCKER", "docker");
        final long begin = System.nanoTime();

        assertTrue(id != null && id.matches("[0-9a-f]{64}"));
        assertTrue(port >= 1024 && port <= 65535);
        assertedOwner(docker, id, name, owner, internal, bind);
        assertEquals(bind, execute(docker, "port", id, internal + "/tcp"));

        if (redis) {
            final RedisCodec<String, byte[]> codec = RedisCodec.of(StringCodec.UTF8, ByteArrayCodec.INSTANCE);
            final List<Long> fsync = node.redis.getCommands().dispatch(() -> "WAITAOF".getBytes(StandardCharsets.US_ASCII), new IntegerListOutput<>(codec), new CommandArgs<>(codec).add(1).add(0).add(2200));

            assertEquals(1L, fsync.getFirst());
        }

        final String target = System.getenv("FOUNDATION_RUN_DOCKER") == null ? id : name;
        execute("docker", "kill", "--signal", "KILL", "--", target);

        try {
            assertFalse(protocolAvailable(port, redis), "Stopped backend still answered its protocol");
            holder.incrementBuffered(item, Properties.COUNT, 3);
            holder.flushBufferedMutations();
            assertEquals(3L, holder.getFailedBufferedMutations().get(item.getId()).mutation().changes().get(Properties.COUNT));
        } finally {
            assertedOwner(docker, id, name, owner, internal, bind);
            execute("docker", "start", "--", target);
            assertEquals(bind, execute(docker, "port", id, internal + "/tcp"));
        }

        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(18L);

        while (true) {
            try {
                assertEquals("PONG", node.redis.getCommands().ping());
                assertEquals(expected, count(node, holder, item));
                break;
            } catch (final RuntimeException unavailable) {
                if (System.nanoTime() >= deadline) {
                    throw unavailable;
                }

                Thread.sleep(100L);
            }
        }

        holder.resolveBufferedMutationFailure(item.getId(), false);
        holder.flushBufferedMutations();

        assertFalse(holder.hasBufferedMutations());
        assertEquals(expected + 3L, count(node, holder, item));
        assertEquals(expected + 3L, direct(holder, Tier.REDIS, item).getCount().longValue());
        System.out.printf("%s,true,3,%d,%d,%d,passed%n", backend, expected + 3L, expected + 3L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin));
    }

    private static void assertedOwner(final String docker, final String id, final String name, final String owner, final int internal, final String bind) throws Exception {
        final String identity = execute(docker, "inspect", "-f", "{{.Id}}|{{.Name}}", id);
        final String labels = execute(docker, "inspect", "-f", "{{range $key,$value := .Config.Labels}}{{$key}}={{$value}};{{end}}", id);
        final String bindings = execute(docker, "inspect", "-f", "{{range $key,$bindings := .HostConfig.PortBindings}}{{range $bindings}}{{$key}}={{.HostIp}}:{{.HostPort}};{{end}}{{end}}", id);

        assertEquals("%s|/%s".formatted(id, name), identity);
        assertTrue(List.of(labels.split(";")).contains("foundation.database.campaign=" + owner));
        assertEquals("%d/tcp=%s;".formatted(internal, bind), bindings);
    }

    private static String execute(final String... command) throws Exception {
        final Process process = new ProcessBuilder(command).redirectErrorStream(true).start();

        try {
            assertTrue(process.waitFor(24L, TimeUnit.SECONDS), "Owned backend operation timed out");
            assertEquals(0, process.exitValue(), "Owned backend operation failed");

            return new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly().waitFor(3L, TimeUnit.SECONDS);
            }
        }
    }

    private static boolean protocolAvailable(final int port, final boolean redis) {
        try (final Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 500);
            socket.setSoTimeout(750);

            final DataOutputStream output = new DataOutputStream(socket.getOutputStream());
            if (redis) {
                output.write("PING\r\n".getBytes(StandardCharsets.US_ASCII));
            } else {
                output.writeInt(8);
                output.writeInt(80877103);
            }

            output.flush();

            return socket.getInputStream().read() >= 0;
        } catch (final IOException unavailable) {
            return false;
        }
    }
}