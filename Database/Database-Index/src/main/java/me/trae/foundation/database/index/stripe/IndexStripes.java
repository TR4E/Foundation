package me.trae.foundation.database.index.stripe;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public final class IndexStripes {

    private static final int STRIPES = 64;

    private final List<Map<UUID, Object>> stripeList = Stream.<Map<UUID, Object>>generate(HashMap::new).limit(STRIPES).collect(Collectors.toCollection(ArrayList::new));

    public Object of(final UUID id) {
        return this.keys(id);
    }

    public Map<UUID, Object> keys(final UUID id) {
        return this.stripeList.get(index(id));
    }

    public void with(final long mask, final Runnable runnable) {
        if (mask == 0L) {
            runnable.run();
            return;
        }

        synchronized (this.stripeList.get(Long.numberOfTrailingZeros(mask))) {
            this.with(mask & (mask - 1L), runnable);
        }
    }

    public static long bit(final UUID id) {
        return 1L << index(id);
    }

    private static int index(final UUID id) {
        return id.hashCode() & (STRIPES - 1);
    }
}