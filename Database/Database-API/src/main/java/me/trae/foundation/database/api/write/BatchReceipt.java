package me.trae.foundation.database.api.write;

import lombok.AllArgsConstructor;

import java.util.Iterator;
import java.util.List;
import java.util.UUID;

@AllArgsConstructor
public final class BatchReceipt {

    private static final ScopedValue<BatchReceipt> CURRENT = ScopedValue.newInstance();

    private final List<Write> writeList;
    private final UUID receiptId;

    public static void run(final List<Write> writes, final UUID receiptId, final Runnable runnable) {
        ScopedValue.where(CURRENT, new BatchReceipt(writes, receiptId)).run(runnable);
    }

    public static UUID forWrites(final List<Write> writes) {
        if (CURRENT.isBound()) {
            final BatchReceipt batchReceipt = CURRENT.get();
            if (batchReceipt.matches(writes)) {
                return batchReceipt.receiptId;
            }
        }

        return UUID.randomUUID();
    }

    private boolean matches(final List<Write> writes) {
        if (this.writeList.size() != writes.size()) {
            return false;
        }

        final Iterator<Write> iterator = writes.iterator();

        for (final Write write : this.writeList) {
            if (write != iterator.next()) {
                return false;
            }
        }

        return true;
    }
}
