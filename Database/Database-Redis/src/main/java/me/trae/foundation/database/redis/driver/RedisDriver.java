package me.trae.foundation.database.redis.driver;

import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;
import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.codec.RedisCodec;
import io.lettuce.core.codec.StringCodec;
import io.lettuce.core.pubsub.StatefulRedisPubSubConnection;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import me.trae.foundation.database.api.driver.Driver;
import me.trae.foundation.database.redis.RedisSettings;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.UUID;

@RequiredArgsConstructor
public final class RedisDriver implements Driver {

    private final ThreadLocal<LockContext> lockContext = new ThreadLocal<>();

    @Getter
    private final RedisSettings settings;

    private RedisClient client;

    private StatefulRedisConnection<String, byte[]> connection;

    private volatile RedisCommands<String, byte[]> commands;

    private boolean closed;

    @Override
    public synchronized void open() {
        if (this.closed) {
            throw new IllegalStateException("Redis driver has been closed");
        }

        if (this.connection != null) {
            return;
        }

        try {
            this.client = RedisClient.create(this.createURI());

            this.connection = this.client.connect(RedisCodec.of(StringCodec.UTF8, ByteArrayCodec.INSTANCE));

            this.commands = this.connection.sync();
        } catch (final RuntimeException exception) {
            try {
                this.closeResources();
            } catch (final RuntimeException suppressed) {
                exception.addSuppressed(suppressed);
            }

            throw exception;
        }
    }

    @Override
    public synchronized void close() {
        if (this.closed) {
            return;
        }

        this.closed = true;

        this.closeResources();
    }

    public RedisCommands<String, byte[]> getCommands() {
        final RedisCommands<String, byte[]> commands = this.commands;
        if (commands == null) {
            throw new IllegalStateException("Redis driver is not open");
        }

        return commands;
    }

    public synchronized StatefulRedisPubSubConnection<String, byte[]> openPubSub() {
        if (this.connection == null) {
            throw new IllegalStateException("Redis driver is not open");
        }

        return this.client.connectPubSub(RedisCodec.of(StringCodec.UTF8, ByteArrayCodec.INSTANCE));
    }

    public void setLockContext(final String key, final UUID token) {
        this.lockContext.set(new LockContext(key, ByteBuffer.allocate(16).putLong(token.getMostSignificantBits()).putLong(token.getLeastSignificantBits()).array()));
    }

    public LockContext getLockContext() {
        return this.lockContext.get();
    }

    public void clearLockContext() {
        this.lockContext.remove();
    }

    private RedisURI createURI() {
        if (this.settings.getTimeout() <= 0L) {
            throw new IllegalArgumentException("Redis timeout must be positive");
        }

        final RedisURI.Builder builder = RedisURI.Builder.redis(this.settings.getHost(), this.settings.getPort())
                .withDatabase(this.settings.getDatabase())
                .withTimeout(Duration.ofMillis(this.settings.getTimeout()));

        final String username = this.settings.getUsername();
        final String password = this.settings.getPassword();

        if (username != null && !username.isBlank()) {
            if (password == null) {
                throw new IllegalArgumentException("Redis username requires a password");
            }

            return builder.withAuthentication(username, password.toCharArray()).build();
        }

        if (password != null && !password.isEmpty()) {
            return builder.withAuthentication("default", password.toCharArray()).build();
        }

        return builder.build();
    }

    private void closeResources() {
        this.commands = null;

        try {
            if (this.connection != null) {
                this.connection.close();
            }
        } finally {
            this.connection = null;

            if (this.client != null) {
                try {
                    this.client.shutdown();
                } finally {
                    this.client = null;
                }
            }
        }
    }

    public record LockContext(String key, byte[] token) {
    }
}