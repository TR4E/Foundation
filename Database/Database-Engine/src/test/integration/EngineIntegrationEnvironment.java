package me.trae.foundation.database.engine.integration;

import io.lettuce.core.KeyScanCursor;
import io.lettuce.core.ScanArgs;
import io.lettuce.core.ScanCursor;
import lombok.Getter;
import lombok.Setter;
import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.converter.ValueConverter;
import me.trae.foundation.database.api.entity.Entity;
import me.trae.foundation.database.api.index.IndexType;
import me.trae.foundation.database.api.property.Property;
import me.trae.foundation.database.api.property.PropertyTag;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.DatabaseEngine;
import me.trae.foundation.database.engine.holder.EntityHolder;
import me.trae.foundation.database.postgres.PostgresSettings;
import me.trae.foundation.database.postgres.driver.PostgresDriver;
import me.trae.foundation.database.postgres.storage.PostgresStorageProvider;
import me.trae.foundation.database.redis.RedisSettings;
import me.trae.foundation.database.redis.driver.RedisDriver;
import me.trae.foundation.database.redis.storage.RedisStorageProvider;
import org.jooq.impl.DSL;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.*;

final class EngineIntegrationEnvironment implements AutoCloseable {

    final String namespace;

    private final List<Node> nodeList = new ArrayList<>();

    EngineIntegrationEnvironment(final String namespace) {
        this.namespace = namespace;
    }

    EngineIntegrationEnvironment() {
        this("test_%s".formatted(UUID.randomUUID().toString().replace("-", "")));
    }

    Node open(final String tenant, final Set<Tier> tiers, final UnaryOperator<RedisDriver> decorateRedis) {
        assumeTrue(!tiers.contains(Tier.REDIS) || System.getenv("FOUNDATION_TEST_REDIS_PORT") != null, "Set FOUNDATION_TEST_REDIS_PORT");
        assumeTrue(!tiers.contains(Tier.POSTGRES) || System.getenv("FOUNDATION_TEST_POSTGRES_PORT") != null, "Set FOUNDATION_TEST_POSTGRES_PORT");

        final Node node = new Node(tenant, tiers);

        this.nodeList.add(node);

        node.open(decorateRedis);

        return node;
    }

    Node open(final String tenant, final Set<Tier> tiers) {
        return this.open(tenant, tiers, UnaryOperator.identity());
    }

    @Override
    public void close() {
        try {
            this.nodeList.stream().filter(node -> node.postgres != null).findFirst().ifPresent(node -> node.postgres.getContext().dropTableIfExists(DSL.name("public", this.namespace)).execute());
        } finally {
            try {
                this.nodeList.stream().filter(node -> node.redis != null).findFirst().ifPresent(node -> this.cleanRedis(node.redis));
            } finally {
                this.nodeList.reversed().forEach(Node::close);
            }
        }
    }

    static void save(final EntityHolder<Item> holder, final Item item) {
        holder.save(item, () -> {}, error -> fail("Save failed", error));
    }

    static void update(final EntityHolder<Item> holder, final Item item, final Consumer<Item> change) {
        holder.update(item, change, () -> {}, error -> fail("Update failed", error));
    }

    static void delete(final EntityHolder<Item> holder, final Item item) {
        holder.delete(item, () -> {}, error -> fail("Delete failed", error));
    }

    static void await(final Duration timeout, final BooleanSupplier condition) throws InterruptedException {
        final long deadline = System.nanoTime() + timeout.toNanos();

        while (!condition.getAsBoolean()) {
            if (System.nanoTime() >= deadline) {
                fail("Condition did not converge within %s".formatted(timeout));
            }

            Thread.sleep(10L);
        }
    }

    private void cleanRedis(final RedisDriver driver) {
        final List<String> keyList = new ArrayList<>();
        final ScanArgs scan = ScanArgs.Builder.matches("*%s*".formatted(this.namespace));

        ScanCursor cursor = ScanCursor.INITIAL;

        do {
            final KeyScanCursor<String> result = driver.getCommands().scan(cursor, scan);

            keyList.addAll(result.getKeys());
            cursor = result;
        } while (!cursor.isFinished());

        if (!keyList.isEmpty()) {
            driver.getCommands().del(keyList.toArray(String[]::new));
        }
    }

    final class Node implements AutoCloseable {

        final DatabaseEngine engine;
        final Set<Tier> tiers;

        PostgresDriver postgres;
        RedisDriver redis;

        private Node(final String tenant, final Set<Tier> tiers) {
            this.engine = new DatabaseEngine(tenant);
            this.tiers = tiers;
        }

        ItemHolder holder(final TenantScope tenantScope, final CoherenceScope coherenceScope) {
            final ItemHolder holder = new ItemHolder(this.engine, EngineIntegrationEnvironment.this.namespace, this.tiers, tenantScope, coherenceScope);

            this.engine.registerHolder(holder);

            return holder;
        }

        @Override
        public void close() {
            try {
                this.engine.close();
            } finally {
                try {
                    if (this.redis != null) {
                        this.redis.close();
                    }
                } finally {
                    if (this.postgres != null) {
                        this.postgres.close();
                    }
                }
            }
        }

        private void open(final UnaryOperator<RedisDriver> decorateRedis) {
            if (this.tiers.contains(Tier.POSTGRES)) {
                final PostgresSettings settings = mock(PostgresSettings.class);

                when(settings.getHost()).thenReturn("127.0.0.1");
                when(settings.getPort()).thenReturn(Integer.parseInt(System.getenv("FOUNDATION_TEST_POSTGRES_PORT")));
                when(settings.getUsername()).thenReturn(System.getenv().getOrDefault("FOUNDATION_TEST_POSTGRES_USER", "foundation_test"));
                when(settings.getPassword()).thenReturn(System.getenv().getOrDefault("FOUNDATION_TEST_POSTGRES_PASSWORD", ""));
                when(settings.getDatabaseName()).thenReturn(System.getenv().getOrDefault("FOUNDATION_TEST_POSTGRES_DATABASE", "postgres"));
                when(settings.getMaximumPoolSize()).thenReturn(4);
                when(settings.getTimeout()).thenReturn(3_000L);

                final PostgresDriver driver = new PostgresDriver(settings);

                driver.open();

                this.postgres = driver;

                PostgresStorageProvider.class.cast(this.engine.getStorageProvider(Tier.POSTGRES)).initialize(this.engine, driver);
            }

            if (this.tiers.contains(Tier.REDIS)) {
                final RedisSettings settings = mock(RedisSettings.class);

                when(settings.getHost()).thenReturn("127.0.0.1");
                when(settings.getPort()).thenReturn(Integer.parseInt(System.getenv("FOUNDATION_TEST_REDIS_PORT")));
                when(settings.getUsername()).thenReturn(System.getenv("FOUNDATION_TEST_REDIS_USERNAME"));
                when(settings.getPassword()).thenReturn(System.getenv("FOUNDATION_TEST_REDIS_PASSWORD"));
                when(settings.getTimeout()).thenReturn(3_000L);

                final RedisDriver driver = decorateRedis.apply(new RedisDriver(settings));

                driver.open();

                this.redis = driver;

                RedisStorageProvider.class.cast(this.engine.getStorageProvider(Tier.REDIS)).initialize(this.engine, driver);
            }
        }
    }

    @Getter
    @Setter
    public static final class Item implements Entity {

        private final UUID id;

        private String code, group, memory;
        private Integer count;

        public Item(final UUID id) {
            this.id = id;
        }
    }

    public static final class Properties {

        public static final Property<Item, String> CODE = Property.create(Item.class, String.class, "code", Item::getCode, Item::setCode, Set.of(PropertyTag.INDEX_UNIQUE), IndexType.UNIQUE, new CodeConverter());
        public static final Property<Item, String> GROUP = Property.create(Item.class, String.class, "category", Item::getGroup, Item::setGroup, Set.of(PropertyTag.INDEX_GROUP), IndexType.BTREE);
        public static final Property<Item, String> MEMORY = Property.create(Item.class, String.class, "memory", Item::getMemory, Item::setMemory, Set.of(PropertyTag.MEMORY, PropertyTag.INDEX_GROUP));
        public static final Property<Item, Integer> COUNT = Property.create(Item.class, Integer.class, "count", Item::getCount, Item::setCount, Set.of());
    }

    static final class ItemHolder extends EntityHolder<Item> {

        private ItemHolder(final DatabaseEngine engine, final String namespace, final Set<Tier> tiers, final TenantScope tenantScope, final CoherenceScope coherenceScope) {
            super(engine, Item.class, Properties.class, namespace, namespace, tiers, tenantScope, coherenceScope);
        }
    }

    private static final class CodeConverter implements ValueConverter<String, String> {

        @Override
        public Class<String> getValueType() {
            return String.class;
        }

        @Override
        public Class<String> getStoredType() {
            return String.class;
        }

        @Override
        public String serialize(final String value) {
            return "code:%s".formatted(value);
        }

        @Override
        public String deserialize(final String stored) {
            return stored.substring("code:".length());
        }
    }
}