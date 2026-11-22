package me.trae.foundation.database.postgres.write;

import me.trae.foundation.database.api.exception.VersionConflictException;
import me.trae.foundation.database.api.write.Write;
import me.trae.foundation.database.api.write.change.Change;
import me.trae.foundation.database.api.write.change.ChangeType;
import me.trae.foundation.database.api.write.change.Decrement;
import me.trae.foundation.database.postgres.field.PostgresFields;
import org.jooq.Condition;
import org.jooq.Field;
import org.jooq.impl.DSL;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

public final class WriteGuards {

    public static boolean guarded(final Write write) {
        for (final Change change : write.getChanges()) {
            if (change.getValue() instanceof Decrement) {
                return true;
            }
        }

        return false;
    }

    public static List<Write> normalise(final List<Write> writes) {
        for (final Write write : writes) {
            if (guarded(write)) {
                return writes.stream()
                        .map(WriteGuards::durable)
                        .collect(Collectors.toCollection(ArrayList::new));
            }
        }

        return writes;
    }

    public static List<Condition> conditions(final Write write) {
        final List<Condition> conditions = new ArrayList<>();

        conditions.add(PostgresFields.ID.eq(write.getKey().getId()));

        if (write.getKey().getTenant() != null) {
            conditions.add(PostgresFields.TENANT.eq(write.getKey().getTenant()));
        }

        final List<Change> guards = guards(write);

        if (guards.isEmpty()) {
            if (write.getExpectedVersion() > 0 && !commutative(write)) {
                conditions.add(PostgresFields.VERSION.eq(write.getExpectedVersion()));
            }

            return conditions;
        }

        guards.forEach(change -> conditions.add(guard(change)));

        return conditions;
    }

    public static long unmatched(final Write write) {
        if (!guarded(write)) {
            throw new VersionConflictException("Update of %s expected version %s".formatted(write.getKey().getId(), write.getExpectedVersion()));
        }

        return Decrement.REFUSED;
    }

    private static Write durable(final Write write) {
        if (!guarded(write)) {
            return write;
        }

        return new Write(write.getKey(), write.getKind(), write.getChanges().stream()
                .map(WriteGuards::durable)
                .collect(Collectors.toCollection(ArrayList::new)), write.getExpectedVersion());
    }

    private static Change durable(final Change change) {
        if (!(change.getValue() instanceof final Decrement decrement)) {
            return change;
        }

        return new Change(change.getColumn(), ChangeType.INCREMENT, -decrement.getDelta());
    }

    private static List<Change> guards(final Write write) {
        return write.getChanges().stream()
                .filter(change -> change.getValue() instanceof Decrement)
                .collect(Collectors.toCollection(ArrayList::new));
    }

    private static boolean commutative(final Write write) {
        if (write.getChanges().isEmpty()) {
            return false;
        }

        return write.getChanges().stream().allMatch(change -> change.getType() == ChangeType.INCREMENT || change.getValue() instanceof Decrement);
    }

    private static Condition guard(final Change change) {
        final Field<Long> field = DSL.field(DSL.name(change.getColumn()), Long.class);

        final Decrement decrement = Decrement.class.cast(change.getValue());

        return DSL.coalesce(field, 0L).sub(decrement.getDelta()).ge(decrement.getFloor());
    }
}