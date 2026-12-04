package me.trae.foundation.database.postgres.type;

import org.jooq.impl.SQLDataType;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

final class PostgresTypeTest {

    @Test
    void resolvesSupportedTypesAndRejectsUnsupportedDeclarations() {
        assertEquals(SQLDataType.UUID, PostgresType.resolve(UUID.class));
        assertEquals(SQLDataType.VARCHAR, PostgresType.resolve(TestStatus.class));
        assertEquals(SQLDataType.VARBINARY, PostgresType.resolve(List.class));
        assertThrows(IllegalArgumentException.class, () -> PostgresType.resolve(Object.class));
        assertThrows(IllegalArgumentException.class, () -> PostgresType.resolve(TreeSet.class));
    }

    @Test
    void collectionsAndEnumsHaveRepeatableRepresentations() {
        final Map<String, List<Integer>> values = Map.of("levels", List.of(1, 2, 3));

        final byte[] bytes = assertInstanceOf(byte[].class, PostgresType.encode(values));
        final Map<?, ?> decoded = PostgresType.decode(bytes, Map.class);

        assertEquals(values, decoded);
        assertNotSame(values.get("levels"), decoded.get("levels"));
        assertEquals("READY", PostgresType.encode(TestStatus.READY));
        assertNull(PostgresType.encode(null));
        assertNull(PostgresType.decode(null, List.class));
    }

    private enum TestStatus {

        READY
    }
}