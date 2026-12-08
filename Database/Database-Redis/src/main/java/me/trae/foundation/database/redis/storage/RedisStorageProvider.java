package me.trae.foundation.database.redis.storage;

import io.lettuce.core.pubsub.RedisPubSubAdapter;
import io.lettuce.core.pubsub.StatefulRedisPubSubConnection;
import me.trae.foundation.database.api.Database;
import me.trae.foundation.database.api.coherence.CoherenceChannel;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.property.Property;
import me.trae.foundation.database.api.storage.DistributedStorageProvider;
import me.trae.foundation.database.api.storage.IndexStorage;
import me.trae.foundation.database.api.storage.Storage;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.concurrency.DistributedLock;
import me.trae.foundation.database.redis.codec.RedisEntityCodec;
import me.trae.foundation.database.redis.coherence.RedisCoherenceChannel;
import me.trae.foundation.database.redis.driver.RedisDriver;
import me.trae.foundation.database.redis.lock.RedisLockBackend;

import java.nio.ByteBuffer;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;

public final class RedisStorageProvider implements DistributedStorageProvider {

    private static final long LOCK_TIMEOUT = 10_000L;
    private static final long LOCK_LEASE = 60_000L;

    private static final ScheduledThreadPoolExecutor RENEWER = new ScheduledThreadPoolExecutor(4, Thread.ofPlatform().daemon().name("redis-lease-", 0L).factory());

    private final ThreadLocal<Runnable> leaseGuard = new ThreadLocal<>();

    private DistributedLock distributedLock;

    private String tenant;

    private volatile RedisDriver redisDriver;

    static {
        RENEWER.setRemoveOnCancelPolicy(true);
    }

    @Override
    public Tier getTier() {
        return Tier.REDIS;
    }

    @Override
    public <Key, Value> Storage<Key, Value> create(final String namespace, final TenantScope tenantScope) {
        return new RedisStorage<>(this.getRedisDriver(), this.resolveNamespace(namespace, tenantScope));
    }

    @Override
    public IndexStorage createIndex(final String namespace, final TenantScope tenantScope) {
        return new RedisIndexStorage(this.getRedisDriver(), this.resolveNamespace(namespace, tenantScope));
    }

    @Override
    public <E extends Entity> Storage<UUID, E> createEntityStorage(final Class<E> entityType, final String namespace, final Map<String, Property<E, ?>> properties, final TenantScope tenantScope) {
        final RedisEntityCodec<E> redisEntityCodec = new RedisEntityCodec<>(entityType, properties);

        return new RedisStorage<>(this.getRedisDriver(), this.resolveNamespace(namespace, tenantScope), redisEntityCodec::encode, redisEntityCodec::decode);
    }

    @Override
    public <Value> Value execute(final String namespace, final UUID id, final Supplier<Value> supplier) {
        this.getRedisDriver();

        final String key = "%s:lock:%s".formatted(namespace, id);

        final long started = System.nanoTime();

        while (true) {
            if (Thread.currentThread().isInterrupted()) {
                throw new IllegalStateException("Distributed lock acquisition interrupted");
            }

            final Optional<DistributedLock.Lease> result = this.distributedLock.tryAcquire(key, LOCK_LEASE);

            if (result.isPresent()) {
                try (final DistributedLock.Lease lease = result.get()) {
                    final AtomicBoolean lost = new AtomicBoolean();
                    final ScheduledFuture<?> renewal = RENEWER.scheduleWithFixedDelay(() -> {
                        try {
                            if (!lease.renew(LOCK_LEASE)) {
                                lost.set(true);
                            }
                        } catch (final RuntimeException exception) {
                            lost.set(true);
                        }
                    }, LOCK_LEASE / 3L, LOCK_LEASE / 3L, TimeUnit.MILLISECONDS);

                    this.redisDriver.setLockContext(key, lease.getToken());

                    this.leaseGuard.set(() -> {
                        if (lost.get() || !lease.renew(LOCK_LEASE)) {
                            throw new IllegalStateException("Distributed lock lease lost for %s".formatted(key));
                        }
                    });

                    try {
                        final Value value = supplier.get();

                        if (lost.get() || !lease.renew(LOCK_LEASE)) {
                            throw new IllegalStateException("Distributed lock lease lost for %s".formatted(key));
                        }

                        return value;
                    } finally {
                        this.redisDriver.clearLockContext();
                        this.leaseGuard.remove();
                        renewal.cancel(false);
                    }
                }
            }

            if (System.nanoTime() - started >= TimeUnit.MILLISECONDS.toNanos(LOCK_TIMEOUT)) {
                throw new IllegalStateException("Distributed lock acquisition timed out for %s".formatted(key));
            }

            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10L));
        }
    }

    @Override
    public void verifyLease() {
        final Runnable guard = this.leaseGuard.get();
        if (guard == null) {
            throw new IllegalStateException("Distributed lock is not held");
        }

        guard.run();
    }

    @Override
    public Consumer<UUID> openChannel(final String namespace, final Consumer<UUID> listener) {
        final BiConsumer<UUID, Boolean> publisher = this.openChannel(namespace, listener, listener);

        return id -> publisher.accept(id, false);
    }

    @Override
    public BiConsumer<UUID, Boolean> openChannel(final String namespace, final Consumer<UUID> listener, final Consumer<UUID> deletionListener) {
        final RedisDriver redisDriver = this.getRedisDriver();

        final String channel = "%s:coherence:%d".formatted(namespace, redisDriver.getSettings().getDatabase());

        final UUID instanceId = UUID.randomUUID();

        final StatefulRedisPubSubConnection<String, byte[]> connection = redisDriver.openPubSub();

        connection.addListener(new RedisPubSubAdapter<>() {

            @Override
            public void message(final String receivedChannel, final byte[] message) {
                if (!channel.equals(receivedChannel) || message == null || (message.length != 32 && message.length != 33)) {
                    return;
                }

                final ByteBuffer buffer = ByteBuffer.wrap(message);

                final UUID sender = new UUID(buffer.getLong(), buffer.getLong());

                if (instanceId.equals(sender)) {
                    return;
                }

                final UUID id = new UUID(buffer.getLong(), buffer.getLong());

                if (buffer.hasRemaining() && buffer.get() == 1) {
                    deletionListener.accept(id);
                    return;
                }

                listener.accept(id);
            }
        });

        try {
            connection.sync().subscribe(channel);
        } catch (final RuntimeException exception) {
            connection.close();

            throw exception;
        }

        return (id, deleted) -> {
            final ByteBuffer byteBuffer = ByteBuffer.allocate(deleted ? 33 : 32).putLong(instanceId.getMostSignificantBits()).putLong(instanceId.getLeastSignificantBits()).putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits());

            if (deleted) {
                byteBuffer.put((byte) 1);
            }

            redisDriver.getCommands().publish(channel, byteBuffer.array());
        };
    }

    @Override
    public CoherenceChannel openTargetedChannel(final String namespace, final Consumer<UUID> listener, final Consumer<UUID> deletionListener, final Consumer<UUID> bulkListener) {
        return new RedisCoherenceChannel(this.getRedisDriver(), namespace, listener, deletionListener, bulkListener);
    }

    public synchronized void initialize(final Database database, final RedisDriver redisDriver) {
        if (this.redisDriver != null) {
            throw new IllegalStateException("RedisStorageProvider is already initialized");
        }

        this.tenant = database.getTenant();

        this.distributedLock = new DistributedLock(new RedisLockBackend(redisDriver));

        this.redisDriver = redisDriver;
    }

    private RedisDriver getRedisDriver() {
        final RedisDriver redisDriver = this.redisDriver;

        if (redisDriver == null) {
            throw new IllegalStateException("RedisStorageProvider is not initialized");
        }

        return redisDriver;
    }

    private String resolveNamespace(final String namespace, final TenantScope tenantScope) {
        if (tenantScope == null) {
            throw new IllegalArgumentException("Invalid tenant scope");
        }

        if (tenantScope == TenantScope.ISOLATED) {
            if (this.tenant == null || this.tenant.isBlank() || this.tenant.contains(":")) {
                throw new IllegalArgumentException("Invalid Redis tenant");
            }

            return "tenant:%s:%s".formatted(this.tenant, namespace);
        }

        if (namespace.startsWith("tenant:")) {
            throw new IllegalArgumentException("Reserved Redis namespace");
        }

        return namespace;
    }
}