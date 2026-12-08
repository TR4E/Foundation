package me.trae.foundation.database.redis.coherence;

import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.pubsub.RedisPubSubAdapter;
import io.lettuce.core.pubsub.StatefulRedisPubSubConnection;
import me.trae.foundation.database.api.coherence.CoherenceChannel;
import me.trae.foundation.database.redis.driver.RedisDriver;
import me.trae.foundation.database.redis.script.RedisScript;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Predicate;

public final class RedisCoherenceChannel implements CoherenceChannel {

    private static final int BATCH_SIZE = 1024;

    private static final RedisScript PUBLISH = new RedisScript("return redis.call('PUBLISH', KEYS[1], ARGV[1]) + redis.call('PUBLISH', KEYS[2], ARGV[1])");

    private final UUID instanceId = UUID.randomUUID();

    private final Map<UUID, Interest> interestMap = new HashMap<>();

    private final RedisDriver redisDriver;

    private final StatefulRedisPubSubConnection<String, byte[]> connection;

    private final String channel;

    private int bulkReaders;

    private boolean bulkSubscribed, bulkPossiblySubscribed;

    private volatile boolean closed;

    public RedisCoherenceChannel(final RedisDriver redisDriver, final String namespace, final Consumer<UUID> listener, final Consumer<UUID> deletionListener, final Consumer<UUID> bulkListener) {
        this.redisDriver = redisDriver;

        this.channel = "%s:coherence:%d".formatted(namespace, redisDriver.getSettings().getDatabase());

        this.connection = redisDriver.openPubSub();

        this.connection.addListener(new RedisPubSubAdapter<>() {

            @Override
            public void message(final String receivedChannel, final byte[] message) {
                if (message == null || (message.length != 32 && message.length != 33)) {
                    return;
                }

                final ByteBuffer buffer = ByteBuffer.wrap(message);

                final UUID sender = new UUID(buffer.getLong(), buffer.getLong());

                if (instanceId.equals(sender)) {
                    return;
                }

                final UUID id = new UUID(buffer.getLong(), buffer.getLong());

                if (channel.equals(receivedChannel)) {
                    bulkListener.accept(id);

                    return;
                }

                if (!resolveChannel(id).equals(receivedChannel)) {
                    return;
                }

                if (buffer.hasRemaining() && buffer.get() == 1) {
                    deletionListener.accept(id);

                    return;
                }

                listener.accept(id);
            }
        });
    }

    @Override
    public synchronized void retain(final Collection<UUID> ids) {
        this.requireOpen();

        final List<UUID> pending = new ArrayList<>();

        for (final UUID id : ids) {
            final Interest interest = this.interestMap.computeIfAbsent(id, _ -> new Interest());

            if (!interest.subscribed) {
                pending.add(id);
            }
        }

        for (int offset = 0; offset < pending.size(); offset += BATCH_SIZE) {
            final List<UUID> batch = pending.subList(offset, Math.min(offset + BATCH_SIZE, pending.size()));

            this.connection.sync().subscribe(batch.stream().map(this::resolveChannel).toArray(String[]::new));

            batch.forEach(id -> this.interestMap.get(id).subscribed = true);
        }

        ids.forEach(id -> this.interestMap.get(id).references++);
    }

    @Override
    public synchronized void release(final Collection<UUID> ids) {
        if (this.closed) {
            return;
        }

        for (final UUID id : ids) {
            final Interest interest = this.interestMap.get(id);

            if (interest == null || interest.references == 0) {
                throw new IllegalStateException("Missing coherence interest for %s".formatted(id));
            }

            interest.references--;
        }
    }

    @Override
    public synchronized void beginBulk() {
        this.requireOpen();

        if (!this.bulkSubscribed) {
            this.bulkPossiblySubscribed = true;

            this.connection.sync().subscribe(this.channel);

            this.bulkSubscribed = true;
        }

        this.bulkReaders++;
    }

    @Override
    public synchronized void endBulk() {
        if (this.closed) {
            return;
        }

        if (this.bulkReaders == 0) {
            throw new IllegalStateException("Missing bulk coherence interest");
        }

        this.bulkReaders--;

        if (this.bulkReaders == 0) {
            try {
                this.unsubscribeBulk();
            } catch (final RuntimeException exception) {
                Thread.currentThread().getUncaughtExceptionHandler().uncaughtException(Thread.currentThread(), exception);
            }
        }
    }

    @Override
    public synchronized void prune(final Predicate<UUID> retained) {
        if (this.closed) {
            return;
        }

        if (this.bulkReaders == 0 && this.bulkPossiblySubscribed) {
            this.unsubscribeBulk();
        }

        final List<UUID> expired = new ArrayList<>();

        this.interestMap.forEach((id, interest) -> {
            if (interest.references == 0 && !retained.test(id)) {
                expired.add(id);
            }
        });

        for (int offset = 0; offset < expired.size(); offset += BATCH_SIZE) {
            final List<UUID> batch = expired.subList(offset, Math.min(offset + BATCH_SIZE, expired.size()));

            batch.forEach(id -> this.interestMap.get(id).subscribed = false);

            this.connection.sync().unsubscribe(batch.stream().map(this::resolveChannel).toArray(String[]::new));

            batch.forEach(this.interestMap::remove);
        }
    }

    @Override
    public void publish(final UUID id, final boolean deleted) {
        this.requireOpen();

        final ByteBuffer byteBuffer = ByteBuffer.allocate(deleted ? 33 : 32).putLong(this.instanceId.getMostSignificantBits()).putLong(this.instanceId.getLeastSignificantBits()).putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits());

        if (deleted) {
            byteBuffer.put((byte) 1);
        }

        PUBLISH.execute(this.redisDriver, ScriptOutputType.INTEGER, new String[]{this.resolveChannel(id), this.channel}, byteBuffer.array());
    }

    @Override
    public synchronized void close() {
        if (this.closed) {
            return;
        }

        this.closed = true;

        this.connection.close();

        this.interestMap.clear();
    }

    private void unsubscribeBulk() {
        this.bulkSubscribed = false;

        this.connection.sync().unsubscribe(this.channel);

        this.bulkPossiblySubscribed = false;
    }

    private String resolveChannel(final UUID id) {
        return "%s:%s".formatted(this.channel, id);
    }

    private void requireOpen() {
        if (this.closed) {
            throw new IllegalStateException("Coherence channel is closed");
        }
    }

    private static final class Interest {

        private int references;

        private boolean subscribed;
    }
}