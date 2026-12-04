package me.trae.foundation.database.redis;

import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;
import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.codec.RedisCodec;
import io.lettuce.core.codec.StringCodec;
import me.trae.foundation.database.api.driver.Driver;

public final class RedisDriver implements Driver {

    private final RedisClient client;

    private StatefulRedisConnection<String, byte[]> connection;

    private volatile RedisCommands<String, byte[]> commands;

    private boolean closed;

    public RedisDriver(final RedisURI redisURI) {
        this.client = RedisClient.create(redisURI);
    }

    @Override
    public synchronized void open() {
        if (this.closed) {
            throw new IllegalStateException("Redis driver has been closed");
        }

        if (this.connection != null) {
            return;
        }

        try {
            this.connection = this.client.connect(RedisCodec.of(StringCodec.UTF8, ByteArrayCodec.INSTANCE));

            this.commands = this.connection.sync();
        } catch (final RuntimeException exception) {
            try {
                this.close();
            } catch (final Exception suppressed) {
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

        this.commands = null;

        try {
            if (this.connection != null) {
                this.connection.close();
            }
        } finally {
            this.connection = null;

            this.client.shutdown();
        }
    }

    public RedisCommands<String, byte[]> getCommands() {
        final RedisCommands<String, byte[]> commands = this.commands;
        if (commands == null) {
            throw new IllegalStateException("Redis driver is not open");
        }

        return commands;
    }
}