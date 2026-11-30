package me.trae.foundation.database.batch;

import me.trae.foundation.database.api.write.change.Change;
import me.trae.foundation.database.api.write.change.ChangeType;
import me.trae.foundation.database.api.write.change.Decrement;
import me.trae.foundation.utilities.UtilJava;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.ListIterator;

public final class ChangeMerge {

    public static List<Change> merge(final List<Change> existing, final List<Change> incoming) {
        if (incoming.size() == 1) {
            final List<Change> replaced = replace(existing, incoming.getFirst());

            if (replaced != null) {
                return replaced;
            }
        }

        final int size = existing.size() + incoming.size();

        final LinkedHashMap<String, Change> columnMap = new LinkedHashMap<>(Math.max(size * 2, 4));

        final List<Change> appended = new ArrayList<>(0);

        existing.forEach(change -> accept(columnMap, appended, change));
        incoming.forEach(change -> accept(columnMap, appended, change));

        if (appended.isEmpty()) {
            return new ArrayList<>(columnMap.values());
        }

        return UtilJava.createCollection(new ArrayList<>(size), changes -> {
            changes.addAll(columnMap.values());
            changes.addAll(appended);
        });
    }

    private static void accept(final LinkedHashMap<String, Change> columnMap, final List<Change> appended, final Change change) {
        if (change.getType() == ChangeType.ADD || change.getType() == ChangeType.REMOVE) {
            appended.add(change);
            return;
        }

        columnMap.merge(change.getColumn(), durable(change), ChangeMerge::combine);
    }

    private static List<Change> replace(final List<Change> existing, final Change incoming) {
        if (incoming.getType() == ChangeType.ADD || incoming.getType() == ChangeType.REMOVE) {
            return null;
        }

        final Change change = durable(incoming);

        for (final ListIterator<Change> listIterator = existing.listIterator(); listIterator.hasNext(); ) {
            final int index = listIterator.nextIndex();
            final Change queued = listIterator.next();

            if (!queued.getColumn().equals(change.getColumn())) {
                continue;
            }

            if (queued.getType() == ChangeType.ADD || queued.getType() == ChangeType.REMOVE) {
                return null;
            }

            final List<Change> merged = new ArrayList<>(existing);

            merged.set(index, combine(durable(queued), change));

            return merged;
        }

        return null;
    }

    private static Change combine(final Change existing, final Change incoming) {
        if (incoming.getType() == ChangeType.SET) {
            return incoming;
        }

        return new Change(existing.getColumn(), existing.getType(), number(existing.getValue()) + number(incoming.getValue()));
    }

    private static Change durable(final Change change) {
        if (!(change.getValue() instanceof final Decrement decrement)) {
            return change;
        }

        return new Change(change.getColumn(), ChangeType.INCREMENT, -decrement.getDelta());
    }

    private static long number(final Object value) {
        return value == null ? 0L : Long.class.cast(value);
    }
}
