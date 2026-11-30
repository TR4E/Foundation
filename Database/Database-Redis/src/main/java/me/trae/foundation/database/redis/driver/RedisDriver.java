package me.trae.foundation.database.redis.driver;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisException;
import io.lettuce.core.RedisFuture;
import io.lettuce.core.RedisURI;
import io.lettuce.core.SetArgs;
import io.lettuce.core.SocketOptions;
import io.lettuce.core.TimeoutOptions;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.async.RedisAsyncCommands;
import io.lettuce.core.api.sync.RedisCommands;
import io.lettuce.core.pubsub.StatefulRedisPubSubConnection;
import io.lettuce.core.resource.ClientResources;
import io.lettuce.core.resource.Delay;
import lombok.CustomLog;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import me.trae.foundation.database.api.exception.ConnectionException;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.IntStream;

@CustomLog
@RequiredArgsConstructor
public final class RedisDriver {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(2);
    private static final Duration COMMAND_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration RECONNECT_MINIMUM = Duration.ofMillis(20);
    private static final Duration RECONNECT_MAXIMUM = Duration.ofMillis(500);

    private static final int POOL = Math.max(4, Runtime.getRuntime().availableProcessors());

    private final RedisSubscriptions subscriptions = new RedisSubscriptions();
    private final AtomicInteger cursor = new AtomicInteger();

    @Getter
    private final String instanceId = UUID.randomUUID().toString();

    @Getter
    private final RedisSettings redisSettings;

    private volatile List<StatefulRedisConnection<String, String>> connectionList = List.of();

    private RedisClient redisClient;
    private volatile ClientResources clientResources;
    private volatile StatefulRedisConnection<String, String> batchConnection;

    private StatefulRedisPubSubConnection<String, String> pubSubConnection;

    public synchronized void connect() {
        if (this.isConnected()) {
            return;
        }

        final List<StatefulRedisConnection<String, String>> openingConnectionList = new ArrayList<>(POOL);
        try {
            this.clientResources = resources();

            this.redisClient = RedisClient.create(this.clientResources, this.createRedisURI());

            this.redisClient.setOptions(options());

            IntStream.range(0, POOL).forEach(_ -> openingConnectionList.add(this.redisClient.connect()));

            this.batchConnection = this.redisClient.connect();
            this.pubSubConnection = this.redisClient.connectPubSub();

            this.subscriptions.attach(this.pubSubConnection);
            this.connectionList = List.copyOf(openingConnectionList);

            if (LOGGER.isInfoEnabled()) {
                LOGGER.info("Connected to Redis at {}:{} with {} connections", this.redisSettings.getHost(), this.redisSettings.getPort(), POOL);
            }
        } catch (final RedisException exception) {
            openingConnectionList.forEach(StatefulRedisConnection::close);
            this.disconnect();
            if (LOGGER.isErrorEnabled()) {
                LOGGER.error("Failed to connect to Redis at {}:{}", this.redisSettings.getHost(), this.redisSettings.getPort(), exception);
            }
            throw new ConnectionException("Failed to connect to Redis at %s:%s".formatted(this.redisSettings.getHost(), this.redisSettings.getPort()), exception);
        }
    }

    public synchronized void disconnect() {
        final List<StatefulRedisConnection<String, String>> closingConnectionList = this.connectionList;
        this.connectionList = List.of();
        this.subscriptions.detach();

        if (this.pubSubConnection != null) {
            this.pubSubConnection.close();

            this.pubSubConnection = null;
        }

        if (this.batchConnection != null) {
            this.batchConnection.close();

            this.batchConnection = null;
        }

        closingConnectionList.forEach(StatefulRedisConnection::close);

        if (this.redisClient != null) {
            this.redisClient.shutdown();

            this.redisClient = null;
        }

        if (this.clientResources != null) {
            this.clientResources.shutdown();

            this.clientResources = null;
            if (LOGGER.isInfoEnabled()) {
                LOGGER.info("Disconnected from Redis at {}:{}", this.redisSettings.getHost(), this.redisSettings.getPort());
            }
        }
    }

    public boolean isConnected() {
        return this.connectionList.stream().anyMatch(StatefulRedisConnection::isOpen);
    }

    public RedisCommands<String, String> getCommands() {
        return this.getConnection(Thread.currentThread().threadId()).sync();
    }

    public RedisAsyncCommands<String, String> getAsyncCommands() {
        return this.getConnection(this.cursor.getAndIncrement()).async();
    }

    public List<Map<String, String>> hashes(final Collection<String> paths) {
        return joined(this.pipeline(paths, RedisAsyncCommands::hgetall));
    }

    public <Key> void hashes(final List<Key> keys, final Function<Key, String> path, final BiConsumer<Key, Map<String, String>> receiver) {
        receive(keys, this.pipeline(keys, (commands, key) -> commands.hgetall(path.apply(key))), receiver);
    }

    public List<String> fields(final Collection<String> paths, final String field) {
        return joined(this.pipeline(paths, (commands, path) -> commands.hget(path, field)));
    }

    public <Key> void fields(final List<Key> keys, final String field, final Function<Key, String> path, final BiConsumer<Key, String> receiver) {
        receive(keys, this.pipeline(keys, (commands, key) -> commands.hget(path.apply(key), field)), receiver);
    }

    public void set(final Map<String, String> values, final Duration ttl) {
        final SetArgs arguments = ttl.isZero() ? null : SetArgs.Builder.px(ttl.toMillis());
        await(this.pipeline(values.entrySet(), (commands, entry) -> arguments == null
                ? commands.set(entry.getKey(), entry.getValue())
                : commands.set(entry.getKey(), entry.getValue(), arguments)));
    }

    public void expire(final Collection<String> paths, final Duration ttl) {
        if (ttl.isZero()) {
            return;
        }

        final long milliseconds = ttl.toMillis();
        await(this.pipeline(paths, (commands, path) -> commands.pexpire(path, milliseconds)));
    }

    public void subscribe(final Map<String, Consumer<String>> listeners) {
        this.subscriptions.subscribe(listeners);
    }

    public void unsubscribe(final String channel) {
        this.subscriptions.unsubscribe(channel);
    }

    private <Key, Value> List<RedisFuture<Value>> pipeline(final Collection<Key> keys, final BiFunction<RedisAsyncCommands<String, String>, Key, RedisFuture<Value>> command) {
        if (keys.isEmpty()) {
            return Collections.emptyList();
        }

        final StatefulRedisConnection<String, String> connection = this.getBatchConnection();
        final RedisAsyncCommands<String, String> commands = connection.async();
        final List<RedisFuture<Value>> futures = new ArrayList<>(keys.size());

        synchronized (connection) {
            connection.setAutoFlushCommands(false);
            try {
                for (final Key key : keys) {
                    futures.add(command.apply(commands, key));
                }
            } finally {
                try {
                    connection.flushCommands();
                } finally {
                    connection.setAutoFlushCommands(true);
                }
            }
        }

        return futures;
    }

    private static void await(final List<? extends RedisFuture<?>> futures) {
        for (final RedisFuture<?> future : futures) {
            future.toCompletableFuture().join();
        }
    }

    private static <Value> List<Value> joined(final List<RedisFuture<Value>> futures) {
        final List<Value> values = new ArrayList<>(futures.size());
        for (final RedisFuture<Value> future : futures) {
            values.add(future.toCompletableFuture().join());
        }

        return values;
    }

    private static <Key, Value> void receive(final List<Key> keys, final List<RedisFuture<Value>> futures, final BiConsumer<Key, Value> receiver) {
        final Iterator<Key> iterator = keys.iterator();

        for (final RedisFuture<Value> redisFuture : futures) {
            receiver.accept(iterator.next(), redisFuture.toCompletableFuture().join());
        }
    }

    private StatefulRedisConnection<String, String> getConnection(final long routingKey) {
        final List<StatefulRedisConnection<String, String>> connectionList = this.connectionList;
        if (connectionList.isEmpty()) {
            throw new ConnectionException("Redis is not connected");
        }

        final int size = connectionList.size();

        final int start = Math.floorMod(routingKey, size);

        final StatefulRedisConnection<String, String> connection = connectionList.get(start);
        if (connection.isOpen()) {
            return connection;
        }

        for (final int offset : IntStream.range(1, size).toArray()) {
            final StatefulRedisConnection<String, String> alternateConnection = connectionList.get((start + offset) % size);
            if (alternateConnection.isOpen()) {
                return alternateConnection;
            }
        }

        throw new ConnectionException("Redis is not connected");
    }

    private StatefulRedisConnection<String, String> getBatchConnection() {
        final StatefulRedisConnection<String, String> current = this.batchConnection;

        if (current == null || !current.isOpen()) {
            throw new ConnectionException("Redis is not connected");
        }

        return current;
    }

    private static ClientResources resources() {
        return ClientResources.builder().reconnectDelay(Delay.exponential(RECONNECT_MINIMUM.toMillis(), RECONNECT_MAXIMUM.toMillis(), TimeUnit.MILLISECONDS, 2)).build();
    }

    private static ClientOptions options() {
        return ClientOptions.builder().autoReconnect(true).socketOptions(SocketOptions.builder().connectTimeout(CONNECT_TIMEOUT).keepAlive(true).build()).timeoutOptions(TimeoutOptions.enabled(COMMAND_TIMEOUT)).build();
    }

    private RedisURI createRedisURI() {
        final RedisURI.Builder builder = RedisURI.builder().withHost(this.redisSettings.getHost()).withPort(this.redisSettings.getPort()).withDatabase(this.redisSettings.getDatabase()).withTimeout(this.redisSettings.getTimeout());

        if (this.redisSettings.getUsername() != null && !this.redisSettings.getUsername().isEmpty()) {
            builder.withAuthentication(this.redisSettings.getUsername(), this.redisSettings.getPassword() == null ? new char[0] : this.redisSettings.getPassword().toCharArray());
        } else if (this.redisSettings.getPassword() != null && !this.redisSettings.getPassword().isEmpty()) {
            builder.withPassword(this.redisSettings.getPassword().toCharArray());
        }

        return builder.build();
    }
}