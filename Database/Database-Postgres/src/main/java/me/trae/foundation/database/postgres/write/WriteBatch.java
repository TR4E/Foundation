package me.trae.foundation.database.postgres.write;

import me.trae.foundation.database.api.write.Write;
import me.trae.foundation.database.api.write.WriteKind;
import me.trae.foundation.database.api.write.change.Change;
import me.trae.foundation.database.api.write.change.ChangeType;
import me.trae.foundation.database.postgres.field.PostgresFields;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.InsertValuesStepN;
import org.jooq.Table;
import org.jooq.impl.DSL;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

public final class WriteBatch {

    private static final int ROWS = 256;

    public static void apply(final DSLContext dslContext, final Table<?> table, final WriteColumns columns, final List<Write> writes) {
        List<Write> pending = writes;

        while (!pending.isEmpty()) {
            final LinkedHashMap<UUID, Write> pass = new LinkedHashMap<>();

            final List<Write> deferred = new ArrayList<>();

            pending.forEach(write -> partition(pass, deferred, write));

            execute(dslContext, table, columns, new ArrayList<>(pass.values()));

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

    private static void execute(final DSLContext dslContext, final Table<?> table, final WriteColumns columns, final List<Write> writes) {
        final LinkedHashMap<String, List<Write>> groupMap = new LinkedHashMap<>();

        writes.forEach(write -> groupMap.computeIfAbsent(signature(write), _ -> new ArrayList<>()).add(write));

        groupMap.values().forEach(group -> group(dslContext, table, columns, group));
    }

    private static void group(final DSLContext dslContext, final Table<?> table, final WriteColumns columns, final List<Write> writes) {
        if (writes.getFirst().getKind() == WriteKind.DELETE) {
            deleteAll(dslContext, table, writes);
            return;
        }

        for (int index = 0; index < writes.size(); index += ROWS) {
            upsertAll(dslContext, table, columns, writes.subList(index, Math.min(index + ROWS, writes.size())));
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

    private static void upsertAll(final DSLContext dslContext, final Table<?> table, final WriteColumns columns, final List<Write> writes) {
        final Write first = writes.getFirst();

        final boolean tenanted = first.getKey().getTenant() != null;

        final List<Field<?>> fields = new ArrayList<>();

        fields.add(PostgresFields.ID);

        if (tenanted) {
            fields.add(PostgresFields.TENANT);
        }

        fields.add(PostgresFields.VERSION);

        first.getChanges().forEach(change -> fields.add(columns.column(change)));

        InsertValuesStepN<?> step = dslContext.insertInto(table, fields);

        final int width = fields.size();

        for (final Write write : writes) {
            step = step.values(row(columns, write, tenanted, width));
        }

        step.onConflict(tenanted ? new Field<?>[]{PostgresFields.TENANT, PostgresFields.ID} : new Field<?>[]{PostgresFields.ID})
                .doUpdate()
                .set(updates(table, first))
                .execute();
    }

    private static Object[] row(final WriteColumns columns, final Write write, final boolean tenanted, final int width) {
        final Object[] values = new Object[width];

        int index = 0;

        values[index++] = write.getKey().getId();

        if (tenanted) {
            values[index++] = write.getKey().getTenant();
        }

        values[index++] = 1L;

        for (final Change change : write.getChanges()) {
            values[index++] = columns.value(change);
        }

        return values;
    }

    private static Map<Field<?>, Object> updates(final Table<?> table, final Write write) {
        final LinkedHashMap<Field<?>, Object> updates = new LinkedHashMap<>();

        updates.put(PostgresFields.VERSION, DSL.field(DSL.name(table.getName(), "version"), Long.class).add(1));

        write.getChanges().forEach(change -> update(updates, table, change));

        return updates;
    }

    private static void update(final LinkedHashMap<Field<?>, Object> updates, final Table<?> table, final Change change) {
        if (change.getType() == ChangeType.INCREMENT) {
            final Field<Long> field = DSL.field(DSL.name(change.getColumn()), Long.class);

            updates.put(field, DSL.coalesce(DSL.field(DSL.name(table.getName(), change.getColumn()), Long.class), DSL.inline(0L)).add(DSL.excluded(field)));
            return;
        }

        final Field<Object> field = DSL.field(DSL.name(change.getColumn()));

        updates.put(field, DSL.excluded(field));
    }

    private static String signature(final Write write) {
        final StringBuilder signature = new StringBuilder(write.getKind().name()).append('|').append(write.getKey().getTenant());

        write.getChanges().forEach(change -> signature.append('|').append(change.getColumn()).append('=').append(change.getType().name()));

        return signature.toString();
    }
}