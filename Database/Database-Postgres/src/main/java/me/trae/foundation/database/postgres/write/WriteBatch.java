package me.trae.foundation.database.postgres.write;

import me.trae.foundation.database.api.write.Write;
import me.trae.foundation.database.api.write.WriteKind;
import me.trae.foundation.database.postgres.field.PostgresFields;
import org.jooq.DSLContext;
import org.jooq.Table;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

public final class WriteBatch {

    private static final int ROWS = 256;

    public static void apply(final DSLContext dslContext, final Table<?> table, final WriteColumns columns, final List<Write> writes) {
        apply(dslContext, table, columns, writes, false);
    }

    public static void applyCounterUpdates(final DSLContext dslContext, final Table<?> table, final WriteColumns columns, final List<Write> writes) {
        apply(dslContext, table, columns, writes, true);
    }

    private static void apply(final DSLContext dslContext, final Table<?> table, final WriteColumns columns, final List<Write> writes, final boolean counters) {
        List<Write> pending = writes;

        while (!pending.isEmpty()) {
            final LinkedHashMap<UUID, Write> pass = new LinkedHashMap<>();

            final List<Write> deferred = new ArrayList<>();

            pending.forEach(write -> partition(pass, deferred, write));

            execute(dslContext, table, columns, new ArrayList<>(pass.values()), counters);

            pending = deferred;
        }
    }

    private static void partition(final LinkedHashMap<UUID, Write> pass, final List<Write> deferred, final Write write) {
        if (pass.containsKey(write.getKey().getId())) {
            deferred.add(write);
            return;
        }

        pass.put(write.getKey().getId(), write);
    }

    private static void execute(final DSLContext dslContext, final Table<?> table, final WriteColumns columns, final List<Write> writes, final boolean counters) {
        final LinkedHashMap<String, List<Write>> groupMap = new LinkedHashMap<>();

        writes.forEach(write -> groupMap.computeIfAbsent(signature(write), _ -> new ArrayList<>()).add(write));

        groupMap.values().forEach(group -> group(dslContext, table, columns, group, counters));
    }

    private static void group(final DSLContext dslContext, final Table<?> table, final WriteColumns columns, final List<Write> writes, final boolean counters) {
        if (writes.getFirst().getKind() == WriteKind.DELETE) {
            deleteAll(dslContext, table, writes);
            return;
        }

        final boolean tenanted = writes.getFirst().getKey().getTenant() != null;

        for (final int index : IntStream.iterate(0, offset -> offset < writes.size(), offset -> offset + ROWS).toArray()) {
            UpsertArrays.apply(dslContext, table, columns, writes.subList(index, Math.min(index + ROWS, writes.size())), tenanted, counters);
        }
    }

    private static void deleteAll(final DSLContext dslContext, final Table<?> table, final List<Write> writes) {
        final List<UUID> ids = writes.stream().map(write -> write.getKey().getId()).distinct().collect(Collectors.toCollection(ArrayList::new));

        final String tenant = writes.getFirst().getKey().getTenant();

        if (tenant == null) {
            dslContext.deleteFrom(table).where(PostgresFields.ID.in(ids)).execute();
            return;
        }

        dslContext.deleteFrom(table).where(PostgresFields.TENANT.eq(tenant)).and(PostgresFields.ID.in(ids)).execute();
    }

    private static String signature(final Write write) {
        final StringBuilder signature = new StringBuilder(write.getKind().name()).append('|').append(write.getKey().getTenant());

        write.getChanges().forEach(change -> signature.append('|').append(change.getColumn()).append('=').append(change.getType().name()));

        return signature.toString();
    }
}