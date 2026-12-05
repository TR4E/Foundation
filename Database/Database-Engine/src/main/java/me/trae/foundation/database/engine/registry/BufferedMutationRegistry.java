package me.trae.foundation.database.engine.registry;

import lombok.CustomLog;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.property.Property;
import me.trae.foundation.database.concurrency.MutationBuffer;
import me.trae.foundation.database.engine.mutation.BufferedMutation;
import me.trae.foundation.database.engine.mutation.FailedBufferedMutation;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

@CustomLog
public final class BufferedMutationRegistry<E extends Entity> {

    private final MutationBuffer<UUID, BufferedMutation<E>> mutationBuffer = new MutationBuffer<>();

    private final ConcurrentHashMap<UUID, FailedBufferedMutation<E>> failedMap = new ConcurrentHashMap<>();

    private final ReentrantReadWriteLock lifecycleLock = new ReentrantReadWriteLock();

    private final Set<Property<E, ?>> properties;

    private boolean closed;

    public BufferedMutationRegistry(final Collection<Property<E, ?>> properties) {
        this.properties = Set.copyOf(properties);
    }

    public <Value extends Number> void increment(final E entity, final Property<E, Value> property, final Value amount) {
        this.add(entity, property, amount, false);
    }

    public <Value extends Number> void decrement(final E entity, final Property<E, Value> property, final Value amount) {
        this.add(entity, property, amount, true);
    }

    public synchronized void flush(final BiConsumer<BufferedMutation<E>, Consumer<Throwable>> writer) {
        final Map<UUID, BufferedMutation<E>> drainedMap = this.mutationBuffer.drain(id -> !this.failedMap.containsKey(id));

        drainedMap.forEach((id, mutation) -> {
            try {
                writer.accept(mutation, exception -> this.fail(id, mutation, exception));
            } catch (final RuntimeException exception) {
                this.fail(id, mutation, exception);
            }
        });
    }

    public Map<UUID, FailedBufferedMutation<E>> getFailures() {
        return Map.copyOf(this.failedMap);
    }

    public synchronized boolean isEmpty() {
        return this.mutationBuffer.isEmpty() && this.failedMap.isEmpty();
    }

    public synchronized void resolveFailure(final UUID id, final boolean committed) {
        final FailedBufferedMutation<E> failed = this.failedMap.get(id);
        if (failed == null) {
            return;
        }

        if (!committed) {
            final BufferedMutation<E> bufferedMutation = failed.mutation();

            this.mutationBuffer.compute(id, (_, pending) -> {
                final Map<Property<E, ?>, Number> changes = new HashMap<>(bufferedMutation.changes());

                if (pending != null) {
                    pending.changes().forEach((property, amount) -> changes.merge(property, amount, this::combine));
                }

                return new BufferedMutation<>(bufferedMutation.entity(), changes);
            });
        }

        this.failedMap.remove(id, failed);
    }

    public void close() {
        this.lifecycleLock.writeLock().lock();

        try {
            this.closed = true;
        } finally {
            this.lifecycleLock.writeLock().unlock();
        }
    }

    private <Value extends Number> void add(final E entity, final Property<E, Value> property, final Value amount, final boolean subtract) {
        this.lifecycleLock.readLock().lock();

        try {
            if (this.closed) {
                throw new IllegalStateException("Buffered mutation registry is closed");
            }

            if (!this.properties.contains(property)) {
                throw new IllegalArgumentException("Property is not registered");
            }

            if (!property.getValueType().isInstance(amount)) {
                throw new IllegalArgumentException("Invalid numeric amount");
            }

            final Number delta = this.convert(amount, subtract);

            this.mutationBuffer.compute(entity.getId(), (_, mutation) -> {
                final BufferedMutation<E> current = mutation != null ? mutation : new BufferedMutation<>(entity, new HashMap<>());

                current.changes().merge(property, delta, this::combine);

                return current;
            });
        } finally {
            this.lifecycleLock.readLock().unlock();
        }
    }

    private void fail(final UUID id, final BufferedMutation<E> mutation, final Throwable cause) {
        final BufferedMutation<E> retained = new BufferedMutation<E>(mutation.entity(), Map.copyOf(mutation.changes()));

        this.failedMap.putIfAbsent(id, new FailedBufferedMutation<>(retained, cause));
    }

    private Number convert(final Number amount, final boolean subtract) {
        return switch (amount) {
            case final Integer value -> subtract ? -value.longValue() : value.longValue();
            case final Long value -> subtract ? Math.negateExact(value) : value;
            case final Float value -> this.finite(subtract ? -value.doubleValue() : value.doubleValue());
            case final Double value -> this.finite(subtract ? -value : value);
            default -> throw new IllegalArgumentException("Unsupported numeric type: " + amount.getClass().getName());
        };
    }

    private Number combine(final Number previous, final Number amount) {
        return switch (previous) {
            case final Long value -> Math.addExact(value, amount.longValue());
            case final Double value -> this.finite(value + amount.doubleValue());
            default -> throw new IllegalArgumentException("Unsupported accumulated numeric type");
        };
    }

    private double finite(final double value) {
        if (!Double.isFinite(value)) {
            throw new ArithmeticException("Non-finite numeric value");
        }

        return value;
    }
}