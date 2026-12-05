package me.trae.foundation.database.postgres;

import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.Setter;
import me.trae.foundation.database.api.converter.ValueConverter;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.index.IndexType;
import me.trae.foundation.database.api.property.Property;
import me.trae.foundation.database.api.property.PropertyTag;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.postgres.driver.PostgresDriver;
import me.trae.foundation.database.postgres.schema.PostgresSchema;
import me.trae.foundation.database.postgres.storage.PostgresStorage;

import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

final class PostgresTestEnvironment {

    static final Property<Item, StringBuilder> LABEL = Property.create(Item.class, StringBuilder.class, "label", Item::getLabel, Item::setLabel, Set.of(PropertyTag.INDEX_UNIQUE), IndexType.UNIQUE, new LabelConverter());
    static final Property<Item, String> MEMORY = Property.create(Item.class, String.class, "memory", Item::getMemory, Item::setMemory, Set.of(PropertyTag.MEMORY));

    static PostgresDriver createDriver(final int maximumPoolSize) {
        final String port = System.getenv("FOUNDATION_TEST_POSTGRES_PORT");

        assumeTrue(port != null, "Set FOUNDATION_TEST_POSTGRES_PORT to a disposable PostgreSQL instance");

        return new PostgresDriver(new Settings("127.0.0.1", Integer.parseInt(port), System.getenv().getOrDefault("FOUNDATION_TEST_POSTGRES_USER", "foundation_test"), System.getenv().getOrDefault("FOUNDATION_TEST_POSTGRES_PASSWORD", ""), System.getenv().getOrDefault("FOUNDATION_TEST_POSTGRES_DATABASE", "postgres"), maximumPoolSize, 1_000L));
    }

    static PostgresStorage<Item> createStorage(final PostgresDriver driver, final String table, final TenantScope scope, final String tenant) {
        final PostgresSchema<Item> schema = new PostgresSchema<>(Item.class, "public", table, scope, Map.of("label", LABEL, "memory", MEMORY));

        schema.initialize(driver);

        return new PostgresStorage<>(driver, schema, tenant);
    }

    static String newTable() {
        return "test_%s".formatted(UUID.randomUUID().toString().replace("-", ""));
    }

    @Getter
    @Setter
    static final class Item implements Entity {

        private final UUID id;

        private StringBuilder label;
        private String memory;

        Item(final UUID id) {
            this.id = id;
        }

        Item(final String label) {
            this(UUID.randomUUID());

            this.label = new StringBuilder(label);
        }
    }

    @AllArgsConstructor
    @Getter
    private static final class Settings implements PostgresSettings {

        private final String host;
        private final int port;
        private final String username, password, databaseName;
        private final int maximumPoolSize;
        private final long timeout;
    }

    private static final class LabelConverter implements ValueConverter<StringBuilder, String> {

        @Override
        public Class<StringBuilder> getValueType() {
            return StringBuilder.class;
        }

        @Override
        public Class<String> getStoredType() {
            return String.class;
        }

        @Override
        public String serialize(final StringBuilder value) {
            return value.toString();
        }

        @Override
        public StringBuilder deserialize(final String stored) {
            return new StringBuilder(stored);
        }
    }
}