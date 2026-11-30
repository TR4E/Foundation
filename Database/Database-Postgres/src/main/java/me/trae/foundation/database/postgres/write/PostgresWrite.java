package me.trae.foundation.database.postgres.write;

import me.trae.foundation.database.api.exception.UncertainCommitException;
import me.trae.foundation.database.api.exception.UncertainWriteException;
import me.trae.foundation.database.api.exception.VersionConflictException;
import me.trae.foundation.database.api.write.Write;
import me.trae.foundation.database.api.write.WriteResult;
import me.trae.foundation.database.api.write.change.Change;
import me.trae.foundation.database.api.write.change.ChangeType;
import me.trae.foundation.database.api.write.change.Decrement;
import me.trae.foundation.database.postgres.field.PostgresFields;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.Record;
import org.jooq.Table;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.postgresql.util.PSQLException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

public final class PostgresWrite {

    public static WriteResult apply(final DSLContext dslContext, final Table<?> table, final WriteColumns columns, final Write write) {
        return switch (write.getKind()) {
            case SAVE -> new WriteResult(save(dslContext, table, columns, write), null);
            case UPDATE -> update(dslContext, table, columns, write);
            case DELETE -> new WriteResult(delete(dslContext, table, write), null);
        };
    }

    public static WriteResult increment(final DSLContext dslContext, final Table<?> table, final Write write, final int count) {
        final Change change = write.getChanges().getFirst();

        final Field<Long> counter = DSL.field(DSL.name(change.getColumn()), Long.class);

        final Record record = dslContext.update(table).set(counter, DSL.coalesce(counter, 0L).add(Long.class.cast(change.getValue()))).set(PostgresFields.VERSION, PostgresFields.VERSION.add(count)).where(WriteGuards.conditions(write)).returningResult(PostgresFields.VERSION, counter).fetchOne();

        if (record == null) {
            return new WriteResult(WriteGuards.unmatched(write), null);
        }

        return new WriteResult(record.get(0, long.class), record.get(1, Long.class));
    }

    public static void applyAll(final DSLContext dslContext, final Table<?> table, final WriteColumns columns, final List<Write> writes) {
        applyAll(dslContext, table, columns, writes, null);
    }

    public static void applyAll(final DSLContext dslContext, final Table<?> table, final WriteColumns columns, final List<Write> writes, final UUID receiptId) {
        final AtomicBoolean readyToCommit = new AtomicBoolean();

        try {
            transaction(dslContext, table, columns, writes, receiptId, readyToCommit);
        } catch (final RuntimeException exception) {
            if (!readyToCommit.get() || commitRejected(exception)) {
                throw exception;
            }

            if (receiptId == null) {
                throw new UncertainWriteException("Could not confirm the PostgreSQL commit for %s".formatted(table.getName()), exception);
            }

            try {
                if (!PostgresCommitReceipt.contains(dslContext, receiptId)) {
                    transaction(dslContext, table, columns, writes, receiptId, new AtomicBoolean());
                }

                return;
            } catch (final RuntimeException recoveryException) {
                if (exception != recoveryException) {
                    exception.addSuppressed(recoveryException);
                }
            }

            throw new UncertainCommitException(receiptId, exception);
        }
    }

    private static void transaction(final DSLContext dslContext, final Table<?> table, final WriteColumns columns, final List<Write> writes, final UUID receiptId, final AtomicBoolean readyToCommit) {
        dslContext.transaction(configuration -> {
            final DSLContext transactionDslContext = DSL.using(configuration);
            if (receiptId == null || PostgresCommitReceipt.insert(transactionDslContext, receiptId)) {
                WriteBatch.apply(transactionDslContext, table, columns, WriteGuards.normalise(writes));
            }

            readyToCommit.set(true);
        });
    }

    private static boolean commitRejected(final RuntimeException exception) {
        if (!(exception instanceof final DataAccessException dataAccessException)) {
            return false;
        }

        final PSQLException postgresException = dataAccessException.getCause(PSQLException.class);
        if (postgresException == null || postgresException.getServerErrorMessage() == null) {
            return false;
        }

        return switch (postgresException.getSQLState()) {
            case "23502", "23503", "23505", "23514", "23P01", "40001", "40P01" -> true;
            default -> false;
        };
    }

    private static long save(final DSLContext dslContext, final Table<?> table, final WriteColumns columns, final Write write) {
        final Map<Field<?>, Object> values = columns.values(write);

        values.put(PostgresFields.ID, write.getKey().getId());

        if (write.getKey().getTenant() != null) {
            values.put(PostgresFields.TENANT, write.getKey().getTenant());
        }

        final LinkedHashMap<Field<?>, Object> inserted = new LinkedHashMap<>(values);

        final LinkedHashMap<Field<?>, Object> updated = new LinkedHashMap<>(values);

        inserted.put(PostgresFields.VERSION, write.getExpectedVersion() + 1);

        updated.put(PostgresFields.VERSION, DSL.field(DSL.name(table.getName(), "version"), Long.class).add(1));

        return dslContext.insertInto(table).set(inserted).onConflict(write.getKey().getTenant() == null ? new Field<?>[]{PostgresFields.ID} : new Field<?>[]{PostgresFields.TENANT, PostgresFields.ID}).doUpdate().set(updated).returningResult(PostgresFields.VERSION).fetchOne(0, long.class);
    }

    private static WriteResult update(final DSLContext dslContext, final Table<?> table, final WriteColumns columns, final Write write) {
        final Field<Long> counter = counter(write);

        final List<Field<?>> returning = new ArrayList<>();

        returning.add(PostgresFields.VERSION);

        if (counter != null) {
            returning.add(counter);
        }

        final Record record = dslContext.update(table).set(columns.values(write)).set(PostgresFields.VERSION, PostgresFields.VERSION.add(1)).where(WriteGuards.conditions(write)).returningResult(returning).fetchOne();

        if (record == null) {
            return new WriteResult(WriteGuards.unmatched(write), null);
        }

        return new WriteResult(record.get(0, long.class), counter == null ? null : record.get(1, Long.class));
    }

    private static Field<Long> counter(final Write write) {
        if (write.getChanges().size() != 1) {
            return null;
        }

        final Change change = write.getChanges().getFirst();

        if (change.getType() != ChangeType.INCREMENT && !(change.getValue() instanceof Decrement)) {
            return null;
        }

        return DSL.field(DSL.name(change.getColumn()), Long.class);
    }

    private static long delete(final DSLContext dslContext, final Table<?> table, final Write write) {
        final int deleted = dslContext.deleteFrom(table).where(WriteGuards.conditions(write)).execute();

        if (deleted == 0 && write.getExpectedVersion() > 0) {
            throw new VersionConflictException("Delete of %s expected version %s".formatted(write.getKey().getId(), write.getExpectedVersion()));
        }

        return write.getExpectedVersion();
    }
}
