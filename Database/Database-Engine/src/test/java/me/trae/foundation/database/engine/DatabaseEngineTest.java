package me.trae.foundation.database.engine;

import lombok.Getter;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.holder.Holder;
import me.trae.foundation.database.api.tier.Tier;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.RETURNS_DEFAULTS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

final class DatabaseEngineTest {

    @Test
    void rejectsUnavailableTiersAndKeepsRegistrationsAfterConflicts() {
        final DatabaseEngine engine = new DatabaseEngine(new ClassLoader(null) {}, "blue");
        final Holder<First> first = holder(First.class, "shared");
        final Holder<Second> second = holder(Second.class, "shared");

        assertEquals("blue", engine.getTenant());
        assertEquals(Set.of(), engine.getAvailableTiers());
        assertFalse(engine.isAvailable(Tier.LOCAL));
        assertThrows(IllegalStateException.class, () -> engine.getStorageProvider(Tier.LOCAL));
        assertThrows(IllegalStateException.class, () -> engine.getHolder(First.class));

        when(first.getAssignedTiers()).thenReturn(Set.of(Tier.LOCAL));

        assertThrows(IllegalArgumentException.class, () -> engine.registerHolder(first));

        when(first.getAssignedTiers()).thenReturn(Set.of());

        engine.registerHolder(first);

        assertSame(first, engine.getHolder(First.class));
        assertThrows(IllegalStateException.class, () -> engine.registerHolder(holder(First.class, "other")));
        assertThrows(IllegalStateException.class, () -> engine.registerHolder(second));
        assertThrows(IllegalStateException.class, () -> engine.getHolder(Second.class));

        when(second.getNamespace()).thenReturn("other");

        engine.registerHolder(second);

        assertSame(second, engine.getHolder(Second.class));
    }

    @SuppressWarnings("unchecked")
    private static <Type extends Entity> Holder<Type> holder(final Class<Type> type, final String namespace) {
        final Holder<Type> holder = mock(Holder.class, invocation -> switch (invocation.getMethod().getName()) {
            case "getEntityType" -> type;
            case "getNamespace" -> namespace;
            case "getAssignedTiers" -> Set.of();
            default -> RETURNS_DEFAULTS.answer(invocation);
        });

        return holder;
    }

    private static final class First implements Entity {

        @Getter
        private final UUID id;

        private First(final UUID id) {
            this.id = id;
        }
    }

    private static final class Second implements Entity {

        @Getter
        private final UUID id;

        private Second(final UUID id) {
            this.id = id;
        }
    }
}