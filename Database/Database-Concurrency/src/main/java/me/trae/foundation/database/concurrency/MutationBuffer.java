package me.trae.foundation.database.concurrency;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.function.Predicate;

public final class MutationBuffer<K, V> {

    private final ConcurrentHashMap<K, V> pendingMap = new ConcurrentHashMap<>();

    public void compute(final K key, final BiFunction<K, V, V> function) {
        this.pendingMap.compute(key, function);
    }

    public Map<K, V> drain(final Predicate<K> predicate) {
        final Map<K, V> drainedMap = new HashMap<>();

        this.pendingMap.forEach((key, _) -> {
            if (drainedMap.containsKey(key) || !predicate.test(key)) {
                return;
            }

            final V value = this.pendingMap.remove(key);
            if (value == null) {
                return;
            }

            drainedMap.put(key, value);
        });

        return drainedMap;
    }

    public int size() {
        return this.pendingMap.size();
    }

    public boolean isEmpty() {
        return this.pendingMap.isEmpty();
    }
}