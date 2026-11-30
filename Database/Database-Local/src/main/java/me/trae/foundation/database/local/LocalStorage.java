package me.trae.foundation.database.local;

import lombok.Getter;
import lombok.RequiredArgsConstructor;
import me.trae.foundation.database.api.storage.Namespace;
import me.trae.foundation.database.api.storage.Storage;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@RequiredArgsConstructor
public final class LocalStorage<Key, Value> implements Storage<Key, Value> {

    private static final int SEQUENCE_BITS = 20;
    private static final long SEQUENCE_MASK = (1L << SEQUENCE_BITS) - 1L;
    private static final int STRIPES = 64;

    private final List<Object> stripeList = Stream.generate(Object::new).limit(STRIPES).collect(Collectors.toCollection(ArrayList::new));

    private final ConcurrentHashMap<Key, Value> valueMap = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Key, Long> ticketMap = new ConcurrentHashMap<>();
    private final ConcurrentSkipListMap<Long, Key> orderMap = new ConcurrentSkipListMap<>();
    private final AtomicLong sequence = new AtomicLong();

    @Getter
    private final Namespace<Key, Value> namespace;

    private final int limit;
    private final Duration ttl;

    private volatile Consumer<Key> eviction = _ -> {};

    @Override
    public Optional<Value> get(final Key key) {
        final Value value = this.valueMap.get(key);

        if (value == null) {
            return Optional.empty();
        }

        if (this.expired(key)) {
            this.evict(key);

            return Optional.empty();
        }

        return Optional.of(value);
    }

    @Override
    public void put(final Key key, final Value value) {
        if (!this.stamped()) {
            this.valueMap.put(key, value);
            return;
        }

        synchronized (this.stripe(key)) {
            this.valueMap.put(key, value);

            this.stamp(key);
        }

        this.bound();
    }

    @Override
    public void remove(final Key key) {
        if (!this.stamped()) {
            this.valueMap.remove(key);
            return;
        }

        synchronized (this.stripe(key)) {
            this.valueMap.remove(key);

            this.unstamp(key);
        }
    }

    @Override
    public boolean remove(final Key key, final Value value) {
        if (!this.stamped()) {
            return this.valueMap.remove(key, value);
        }

        synchronized (this.stripe(key)) {
            if (!this.valueMap.remove(key, value)) {
                return false;
            }

            this.unstamp(key);

            return true;
        }
    }

    @Override
    public boolean contains(final Key key) {
        if (!this.valueMap.containsKey(key)) {
            return false;
        }

        if (this.expired(key)) {
            this.evict(key);

            return false;
        }

        return true;
    }

    @Override
    public Collection<Value> values() {
        this.expire();

        return this.valueMap.values();
    }

    @Override
    public void refresh(final Key key) {
        if (!this.stamped()) {
            return;
        }

        synchronized (this.stripe(key)) {
            if (!this.valueMap.containsKey(key)) {
                return;
            }

            this.stamp(key);
        }
    }

    @Override
    public void onEviction(final Consumer<Key> listener) {
        this.eviction = listener;
    }

    public void expire() {
        if (this.ttl.isZero()) {
            return;
        }

        final long horizon = System.currentTimeMillis() - this.ttl.toMillis();

        Map.Entry<Long, Key> entry = this.orderMap.firstEntry();

        while (entry != null && entry.getKey() >> SEQUENCE_BITS <= horizon) {
            final Map.Entry<Long, Key> next = this.orderMap.higherEntry(entry.getKey());

            this.discard(entry);

            entry = next;
        }
    }

    public void clear() {
        this.valueMap.clear();
        this.ticketMap.clear();
        this.orderMap.clear();
    }

    private Object stripe(final Key key) {
        return this.stripeList.get(Math.floorMod(key.hashCode(), STRIPES));
    }

    private void stamp(final Key key) {
        if (!this.stamped()) {
            return;
        }

        final Long previous = this.ticketMap.get(key);

        if (previous != null) {
            this.orderMap.remove(previous);
        }

        final Long ticket = System.currentTimeMillis() << SEQUENCE_BITS | this.sequence.getAndIncrement() & SEQUENCE_MASK;

        this.ticketMap.put(key, ticket);

        this.orderMap.put(ticket, key);
    }

    private void unstamp(final Key key) {
        if (!this.stamped()) {
            return;
        }

        final Long ticket = this.ticketMap.remove(key);

        if (ticket == null) {
            return;
        }

        this.orderMap.remove(ticket);
    }

    private boolean stamped() {
        return !this.ttl.isZero() || this.limit > 0;
    }

    private boolean expired(final Key key) {
        if (this.ttl.isZero()) {
            return false;
        }

        final Long ticket = this.ticketMap.get(key);

        return ticket != null && System.currentTimeMillis() - (ticket >> SEQUENCE_BITS) >= this.ttl.toMillis();
    }

    private void bound() {
        Map.Entry<Long, Key> entry = this.orderMap.firstEntry();

        while (entry != null && this.excess(entry)) {
            final Map.Entry<Long, Key> next = this.orderMap.higherEntry(entry.getKey());

            this.discard(entry);

            entry = next;
        }
    }

    private boolean excess(final Map.Entry<Long, Key> entry) {
        if (!this.ticketMap.containsKey(entry.getValue())) {
            return true;
        }

        return this.limit > 0 && this.valueMap.size() > this.limit;
    }

    private void discard(final Map.Entry<Long, Key> entry) {
        if (!this.orderMap.remove(entry.getKey(), entry.getValue())) {
            return;
        }

        this.evict(entry.getValue(), entry.getKey());
    }

    private void evict(final Key key, final Long ticket) {
        if (!this.detach(key, ticket)) {
            return;
        }

        this.eviction.accept(key);
    }

    private void evict(final Key key) {
        this.evict(key, this.ticketMap.get(key));
    }

    private boolean detach(final Key key, final Long ticket) {
        synchronized (this.stripe(key)) {
            final Long current = this.ticketMap.get(key);

            if (current != null && ticket != null && current.longValue() != ticket.longValue()) {
                return false;
            }

            final boolean removed = this.valueMap.remove(key) != null;

            this.unstamp(key);

            return removed;
        }
    }
}