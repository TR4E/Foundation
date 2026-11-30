package me.trae.foundation.database.postgres.write;

import me.trae.foundation.database.api.write.Write;
import me.trae.foundation.database.api.write.change.Change;
import me.trae.foundation.database.api.write.change.ChangeType;
import org.jooq.DSLContext;
import org.jooq.Table;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import java.util.ListIterator;
import java.util.UUID;
import java.util.stream.IntStream;

public final class UpsertArrays {

    private static final String SOURCE = "s";

    public static void apply(final DSLContext dslContext, final Table<?> table, final WriteColumns columns, final List<Write> writes, final boolean tenanted) {
        apply(dslContext, table, columns, writes, tenanted, false);
    }

    public static void apply(final DSLContext dslContext, final Table<?> table, final WriteColumns columns, final List<Write> writes, final boolean tenanted, final boolean counters) {
        final List<Change> changes = writes.getFirst().getChanges();
        final int offset = tenanted ? 2 : 1;
        final String[] typeArray = new String[offset + changes.size()];
        typeArray[0] = "uuid";

        if (tenanted) {
            typeArray[1] = "text";
        }

        IntStream.range(0, changes.size()).forEach(index -> typeArray[offset + index] = columns.type(changes.get(index).getColumn()));

        final String sql = counters ? update(table, changes, tenanted, typeArray, offset) : upsert(table, changes, tenanted, typeArray, offset);

        dslContext.connection(connection -> execute(connection, sql, columns, writes, typeArray, offset));
    }

    private static void execute(final Connection connection, final String sql, final WriteColumns columns, final List<Write> writes, final String[] typeArray, final int offset) throws SQLException {
        final Array[] array = new Array[typeArray.length];

        try (final PreparedStatement statement = connection.prepareStatement(sql)) {
            for (final int index : IntStream.range(0, array.length).toArray()) {
                final String type = typeArray[index];
                final Object[] values = switch (index) {
                    case 0 -> ids(writes);
                    case 1 -> offset == 2 ? tenants(writes) : column(columns, writes, type, 0);
                    default -> column(columns, writes, type, index - offset);
                };

                array[index] = connection.createArrayOf(type, values);
                statement.setArray(index + 1, array[index]);
            }

            statement.executeUpdate();
        } finally {
            for (final Array value : array) {
                if (value != null) {
                    value.free();
                }
            }
        }
    }

    private static UUID[] ids(final List<Write> writes) {
        final UUID[] ids = new UUID[writes.size()];

        for (final ListIterator<Write> iterator = writes.listIterator(); iterator.hasNext(); ) {
            ids[iterator.nextIndex()] = iterator.next().getKey().getId();
        }

        return ids;
    }

    private static String[] tenants(final List<Write> writes) {
        final String[] tenants = new String[writes.size()];

        for (final ListIterator<Write> iterator = writes.listIterator(); iterator.hasNext(); ) {
            tenants[iterator.nextIndex()] = iterator.next().getKey().getTenant();
        }

        return tenants;
    }

    private static Object[] column(final WriteColumns columns, final List<Write> writes, final String type, final int position) {
        final int size = writes.size();
        final Object[] values = switch (type) {
            case "bytea" -> new byte[size][];
            case "uuid" -> new UUID[size];
            case "text" -> new String[size];
            case "boolean" -> new Boolean[size];
            case "smallint" -> new Short[size];
            case "integer" -> new Integer[size];
            case "bigint" -> new Long[size];
            case "real" -> new Float[size];
            case "double precision" -> new Double[size];
            default -> new Object[size];
        };

        for (final ListIterator<Write> iterator = writes.listIterator(); iterator.hasNext(); ) {
            values[iterator.nextIndex()] = columns.value(iterator.next().getChanges().get(position));
        }

        return values;
    }

    private static String upsert(final Table<?> table, final List<Change> changes, final boolean tenanted, final String[] typeArray, final int offset) {
        final String name = quoted(table.getName());

        final StringBuilder insert = new StringBuilder("insert into ").append(name).append(" (").append(quoted("id"));

        final StringBuilder select = new StringBuilder("select ").append(source("id"));

        if (tenanted) {
            insert.append(", ").append(quoted("tenant"));

            select.append(", ").append(source("tenant"));
        }

        insert.append(", ").append(quoted("version"));

        select.append(", 1");

        for (final Change change : changes) {
            insert.append(", ").append(quoted(change.getColumn()));

            select.append(", ").append(source(change.getColumn()));
        }

        insert.append(") ").append(select).append(' ').append(source(changes, tenanted, typeArray, offset)).append(" on conflict (");

        if (tenanted) {
            insert.append(quoted("tenant")).append(", ");
        }

        insert.append(quoted("id")).append(") do update set ").append(quoted("version")).append(" = (").append(name).append('.').append(quoted("version")).append(" + 1)");

        changes.forEach(change -> insert.append(", ").append(assignment(name, change)));

        return insert.toString();
    }

    private static String update(final Table<?> table, final List<Change> changes, final boolean tenanted, final String[] typeArray, final int offset) {
        final String target = quoted("target");
        final String version = quoted("version");
        final StringBuilder stringBuilder = new StringBuilder(
                "update %s as %s set %s = %s.%s + 1".formatted(quoted(table.getName()), target, version, target, version)
        );

        changes.forEach(change -> {
            final String column = quoted(change.getColumn());

            stringBuilder.append(", %s = coalesce(%s.%s, 0) + %s".formatted(column, target, column, source(change.getColumn())));
        });

        stringBuilder.append(' ').append(source(changes, tenanted, typeArray, offset));
        stringBuilder.append(" where %s.%s = %s".formatted(target, quoted("id"), source("id")));

        if (tenanted) {
            stringBuilder.append(" and %s.%s = %s".formatted(target, quoted("tenant"), source("tenant")));
        }

        return stringBuilder.toString();
    }

    private static String source(final List<Change> changes, final boolean tenanted, final String[] typeArray, final int offset) {
        final StringBuilder source = new StringBuilder("from unnest(cast(? as uuid[])");
        final StringBuilder alias = new StringBuilder(") as ").append(quoted(SOURCE)).append(" (").append(quoted("id"));

        if (tenanted) {
            source.append(", cast(? as text[])");
            alias.append(", ").append(quoted("tenant"));
        }

        for (final ListIterator<Change> iterator = changes.listIterator(); iterator.hasNext(); ) {
            final int index = iterator.nextIndex();
            final Change change = iterator.next();
            source.append(", cast(? as ").append(typeArray[offset + index]).append("[])");
            alias.append(", ").append(quoted(change.getColumn()));
        }

        return source.append(alias).append(')').toString();
    }

    private static String assignment(final String name, final Change change) {
        final String column = quoted(change.getColumn());

        if (change.getType() == ChangeType.INCREMENT) {
            return "%s = (coalesce(%s.%s, 0) + excluded.%s)".formatted(column, name, column, column);
        }

        return "%s = excluded.%s".formatted(column, column);
    }

    private static String source(final String column) {
        return "%s.%s".formatted(quoted(SOURCE), quoted(column));
    }

    private static String quoted(final String name) {
        return "\"%s\"".formatted(name.replace("\"", "\"\""));
    }
}