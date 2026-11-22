package me.trae.foundation.database.postgres.field;

import lombok.experimental.UtilityClass;
import org.jooq.Field;
import org.jooq.impl.DSL;

import java.util.UUID;

@UtilityClass
public final class PostgresFields {

    public final Field<UUID> ID = DSL.field(DSL.name("id"), UUID.class);
    public final Field<Long> VERSION = DSL.field(DSL.name("version"), Long.class);
    public final Field<String> TENANT = DSL.field(DSL.name("tenant"), String.class);
}