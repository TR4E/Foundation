package me.trae.foundation.database.postgres.write;

import me.trae.foundation.database.api.write.Write;
import me.trae.foundation.database.api.write.WriteKind;
import me.trae.foundation.database.api.write.WriteResult;
import me.trae.foundation.database.api.write.change.Change;
import me.trae.foundation.database.api.write.change.ChangeType;
import me.trae.foundation.database.api.write.change.Decrement;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;

public final class CounterFolder {

    private static final int ROUNDS = 16;

    private final ConcurrentHashMap<CounterKey, CounterBatch> batchMap = new ConcurrentHashMap<>();

    public WriteResult apply(final Write write, final BiFunction<Write, Integer, WriteResult> applier) {
        final CounterKey counterKey = new CounterKey(write.getKey(), write.getChanges().getFirst().getColumn());

        final CounterBatch batch = this.batchMap.computeIfAbsent(counterKey, _ -> new CounterBatch());

        final CounterSlot slot = batch.join(delta(write));

        batch.lock();

        try {
            this.lead(write, batch, applier);
        } finally {
            batch.unlock();

            if (batch.isIdle()) {
                this.batchMap.remove(counterKey, batch);
            }
        }

        return slot.result();
    }

    public static boolean foldable(final Write write) {
        if (write.getKind() != WriteKind.UPDATE || write.getChanges().size() != 1) {
            return false;
        }

        final Change change = write.getChanges().getFirst();

        if (change.getType() != ChangeType.INCREMENT || change.getValue() instanceof Decrement) {
            return false;
        }

        return change.getValue() instanceof Long;
    }

    private void lead(final Write write, final CounterBatch batch, final BiFunction<Write, Integer, WriteResult> applier) {
        for (int round = 0; round < ROUNDS && batch.isPending(); round++) {
            this.fold(write, batch, applier);
        }
    }

    private void fold(final Write write, final CounterBatch batch, final BiFunction<Write, Integer, WriteResult> applier) {
        final List<CounterSlot> slotList = batch.drain();

        if (slotList.isEmpty()) {
            return;
        }

        long total = 0L;

        for (final CounterSlot pending : slotList) {
            total += pending.getDelta();
        }

        try {
            distribute(slotList, applier.apply(folded(write, total), slotList.size()), total);
        } catch (final RuntimeException exception) {
            slotList.forEach(pending -> pending.fail(exception));

            throw exception;
        }
    }

    private static void distribute(final List<CounterSlot> slotList, final WriteResult result, final long total) {
        if (result.getValue() == null) {
            slotList.forEach(pending -> pending.settle(result));
            return;
        }

        final long base = result.getValue() - total;

        final long version = result.getVersion() - slotList.size();

        long applied = 0L;

        for (int index = 0; index < slotList.size(); index++) {
            final CounterSlot pending = slotList.get(index);

            applied += pending.getDelta();

            pending.settle(new WriteResult(version + index + 1, base + applied));
        }
    }

    private static Write folded(final Write write, final long total) {
        final Change change = write.getChanges().getFirst();

        return new Write(write.getKey(), write.getKind(), List.of(new Change(change.getColumn(), ChangeType.INCREMENT, total)), write.getExpectedVersion());
    }

    private static long delta(final Write write) {
        return Long.class.cast(write.getChanges().getFirst().getValue());
    }
}