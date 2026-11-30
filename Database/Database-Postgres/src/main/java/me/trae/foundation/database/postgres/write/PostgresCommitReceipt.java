package me.trae.foundation.database.postgres.write;

import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.Table;
import org.jooq.impl.DSL;

import java.util.List;
import java.util.UUID;

public final class PostgresCommitReceipt {

    private static final Table<?> TABLE = DSL.table(DSL.name("foundation_commit_receipt"));

    private static final Field<UUID> ID = DSL.field(DSL.name("id"), UUID.class);

    public static String statement() {
        return "CREATE TABLE IF NOT EXISTS foundation_commit_receipt (id uuid PRIMARY KEY)";
    }

    public static boolean contains(final DSLContext dslContext, final UUID receiptId) {
        return dslContext.fetchExists(dslContext.selectOne().from(TABLE).where(ID.eq(receiptId)));
    }

    public static void retire(final DSLContext dslContext, final List<UUID> receiptIdList) {
        dslContext.deleteFrom(TABLE)
                .where(ID.eq(DSL.any(receiptIdList.toArray(UUID[]::new))))
                .queryTimeout(5)
                .execute();
    }

    static boolean insert(final DSLContext dslContext, final UUID receiptId) {
        return dslContext.insertInto(TABLE)
                .set(ID, receiptId)
                .onConflict(ID)
                .doNothing()
                .execute() == 1;
    }
}