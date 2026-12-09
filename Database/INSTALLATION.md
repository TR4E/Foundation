<h1 align="center">Database</h1>

<p align="center">Install the Database framework, initialize its storage providers, and register a typed Holder.</p>

<p align="center">
  <a href="https://openjdk.org/projects/jdk/25/"><img alt="Java 25" src="https://img.shields.io/badge/Java-25-ED8B00?logo=openjdk&logoColor=white"></a>
  <a href="https://maven.apache.org/"><img alt="Maven" src="https://img.shields.io/badge/Maven-Multi--module-C71A36?logo=apachemaven&logoColor=white"></a>
  <a href="https://www.postgresql.org/"><img alt="PostgreSQL 17" src="https://img.shields.io/badge/PostgreSQL-17-4169E1?logo=postgresql&logoColor=white"></a>
  <a href="https://redis.io/"><img alt="Redis 7" src="https://img.shields.io/badge/Redis-7-DC382D?logo=redis&logoColor=white"></a>
</p>

Use the same entity and property definitions across all four profiles below. The [README](README.md) explains the architecture, and [TEST.md](TEST.md) covers verification and benchmarks.

## Contents

<details>
<summary>On this page</summary>

- [Requirements](#requirements)
- [Dependency](#dependency)
- [Engine and storage providers](#engine-and-storage-providers)
- [Driver settings](#driver-settings)
- [Entities and properties](#entities-and-properties)
  - [Collection property factories](#collection-property-factories)
- [Holder registration](#holder-registration)
- [Storage profiles](#storage-profiles)
- [Entity operations](#entity-operations)
- [Queries](#queries)
- [Numerical mutations](#numerical-mutations)
- [Shutdown](#shutdown)
- [Troubleshooting](#troubleshooting)

</details>

## Requirements

| Requirement | Use |
| --- | --- |
| JDK 25 and Maven | Compile and run Foundation. Check the JVM selected by Maven with `mvn -version`. |
| Foundation artifacts | Install from this repository or resolve the same coordinates from your artifact repository. |
| Redis | Required for any Holder that assigns `Tier.REDIS`. The reported Windows post-fix campaign used Redis 7.4.12. |
| PostgreSQL | Required for any Holder that assigns `Tier.POSTGRES`. The reported Windows post-fix campaign used PostgreSQL 17.11. |
| Lombok annotation processing | Required in your application when copying the annotated examples below. Foundation's provided Lombok dependency stays out of the application runtime. |

## Dependency

Install all six libraries from the Foundation repository root.

```shell
mvn -f Database/pom.xml install
```

| Artifact | Add when |
| --- | --- |
| `Database-Engine` | You want `DatabaseEngine` and `EntityHolder`. It brings API and Concurrency transitively. |
| `Database-API` | A separate library needs only the contracts or implements a provider. |
| `Database-Concurrency` | An application uses the concurrency primitives independently of the Engine. |
| `Database-Local` | A Holder assigns LOCAL for in-process storage or caching. |
| `Database-Redis` | A Holder assigns REDIS for authoritative remote storage, caching, or distributed coordination. |
| `Database-Postgres` | A Holder assigns POSTGRES for durable entity storage. |

Add the dependencies for your selected profile. All six use group ID `me.trae.foundation.database` and version `1.0-SNAPSHOT`.

```xml
<dependencies>
    <!-- Database Engine -->
    <dependency>
        <groupId>me.trae.foundation.database</groupId>
        <artifactId>Database-Engine</artifactId>
        <version>1.0-SNAPSHOT</version>
    </dependency>

    <!-- LOCAL storage -->
    <dependency>
        <groupId>me.trae.foundation.database</groupId>
        <artifactId>Database-Local</artifactId>
        <version>1.0-SNAPSHOT</version>
    </dependency>

    <!-- PostgreSQL storage -->
    <dependency>
        <groupId>me.trae.foundation.database</groupId>
        <artifactId>Database-Postgres</artifactId>
        <version>1.0-SNAPSHOT</version>
    </dependency>

    <!-- Redis storage -->
    <dependency>
        <groupId>me.trae.foundation.database</groupId>
        <artifactId>Database-Redis</artifactId>
        <version>1.0-SNAPSHOT</version>
    </dependency>

    <!-- Lombok -->
    <dependency>
        <groupId>org.projectlombok</groupId>
        <artifactId>lombok</artifactId>
        <version>1.18.46</version>
        <scope>provided</scope>
    </dependency>
</dependencies>
```

Set the application's compiler release to 25 and add Lombok to its annotation processors when using the sample types.

```xml
<build>
    <plugins>
        <!-- Java compilation -->
        <plugin>
            <artifactId>maven-compiler-plugin</artifactId>
            <version>3.16.0</version>
            <configuration>
                <release>25</release>
                <annotationProcessorPaths>
                    <path>
                        <groupId>org.projectlombok</groupId>
                        <artifactId>lombok</artifactId>
                        <version>1.18.46</version>
                    </path>
                </annotationProcessorPaths>
            </configuration>
        </plugin>
    </plugins>
</build>
```

## Engine and storage providers

1. Create a `DatabaseEngine` with the application's tenant identifier. Use `new DatabaseEngine(classLoader, tenant)` when the providers are visible through a specific class loader.
2. Keep each selected provider on the runtime classpath. The Engine discovers its `META-INF/services/me.trae.foundation.database.api.storage.StorageProvider` entry through `ServiceLoader`. Preserve these descriptors if you package a combined JAR.
3. For REDIS or POSTGRES, open the concrete driver and initialize the discovered provider with `initialize(database, driver)`. The concrete provider exposes this method. Initialize it once per Engine, before constructing the Holder.
4. Construct and register the Holder. Its constructor creates the stores and indexes and opens the invalidation channel for distributed coherence.

`database.getAvailableTiers()` and `database.isAvailable(tier)` report provider discovery. LOCAL needs only `Database-Local` on the classpath. The provider creates in-process stores for each Holder.

## Driver settings

Place each example public type in its own file under `com.example.shop`. The settings classes implement the existing interfaces and use Lombok to supply the getters and constructors.

### PostgreSQL

```java
package com.example.shop;

import lombok.AllArgsConstructor;
import lombok.Getter;
import me.trae.foundation.database.postgres.PostgresSettings;

@AllArgsConstructor
@Getter
public final class ApplicationPostgresSettings implements PostgresSettings {

    private final String host;
    private final int port;
    private final String username, password, databaseName;
    private final int maximumPoolSize;
    private final long timeout;
}
```

```java
final PostgresSettings postgresSettings = new ApplicationPostgresSettings("127.0.0.1", 5432, System.getenv("POSTGRES_USER"), System.getenv("POSTGRES_PASSWORD"), "shop", 4, 3_000L);
```

Provide an existing database and credentials with the permissions needed for the module's schema, table, column, index, and data operations. The provider uses the `public` schema. The driver applies `getMaximumPoolSize()` to HikariCP and `getTimeout()` in milliseconds to pool acquisition. jOOQ query timeout uses that duration rounded up to whole seconds.

### Redis

```java
package com.example.shop;

import lombok.AllArgsConstructor;
import lombok.Getter;
import me.trae.foundation.database.redis.RedisSettings;

@AllArgsConstructor
@Getter
public final class ApplicationRedisSettings implements RedisSettings {

    private final String host;
    private final int port;
    private final String username, password;
    private final int database;
    private final long timeout;
}
```

```java
final RedisSettings redisSettings = new ApplicationRedisSettings("127.0.0.1", 6379, System.getenv("REDIS_USERNAME"), System.getenv("REDIS_PASSWORD"), 0, 3_000L);
```

`getTimeout()` is a positive duration in milliseconds. A supplied username requires a password. A password with an empty or absent username authenticates as `default`. Set matching Redis database numbers and namespaces on cooperating instances.

## Entities and properties

### Entity

Implement `Entity` with a `UUID getId()` accessor and a constructor taking exactly one `UUID`. The Engine, Redis, and PostgreSQL use that constructor to make copies or decode stored data. The example stores the ID in a final field and uses it for equality and hashing. `reference` is a separate native UUID property across all three tiers.

```java
package com.example.shop;

import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import me.trae.foundation.database.api.entity.Entity;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@EqualsAndHashCode(onlyExplicitlyIncluded = true)
@RequiredArgsConstructor
@Getter
@Setter
public final class Account implements Entity {

    @EqualsAndHashCode.Include
    private final UUID id;

    private Long buttonClicks = 0L, blocksBroken = 0L;
    private String email, displayName, sessionNote;
    private UUID reference;
    private Coordinate coordinate;
    private List<String> aliases;
    private Set<UUID> teamIds;
    private Map<String, Integer> preferences;
}
```

### ValueConverter

`Coordinate` groups three numeric values in an application type. Its converter stores them as deterministic, semicolon-delimited text using `String`, a type supported by both PostgreSQL and Redis.

```java
package com.example.shop;

public record Coordinate(double x, double y, double z) {
}
```

```java
package com.example.shop;

import me.trae.foundation.database.api.converter.ValueConverter;

public final class CoordinateConverter implements ValueConverter<Coordinate, String> {

    @Override
    public Class<Coordinate> getValueType() {
        return Coordinate.class;
    }

    @Override
    public Class<String> getStoredType() {
        return String.class;
    }

    @Override
    public String serialize(final Coordinate value) {
        return "%s;%s;%s".formatted(value.x(), value.y(), value.z());
    }

    @Override
    public Coordinate deserialize(final String stored) {
        final String[] parts = stored.split(";");

        return new Coordinate(Double.parseDouble(parts[0]), Double.parseDouble(parts[1]), Double.parseDouble(parts[2]));
    }
}
```

Attach the converter to the property. Assign `Coordinate` instances through `setCoordinate()` and read them back through `getCoordinate()`. The Holder and backends invoke `serialize()` and `deserialize()` internally. The Engine round-trips converted values when copying entities and compares their stored representations during change detection. If you index a converted property, the stored representation also determines key equality.

### Property declarations

Declare each property as an accessible static field on the property class passed to the Holder. Use lower camel case for the property name passed to `Property.create`, such as `buttonClicks`. Reuse that `Property` instance for lookups. `REFERENCE` needs no converter. `COORDINATE` attaches its converter directly.

```java
package com.example.shop;

import me.trae.foundation.database.api.index.IndexType;
import me.trae.foundation.database.api.property.Property;
import me.trae.foundation.database.api.property.PropertyTag;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public final class AccountProperties {

    public static final Property<Account, String> EMAIL = Property.create(
            Account.class,
            String.class,
            "email",
            Account::getEmail,
            Account::setEmail,
            Set.of(PropertyTag.INDEX_UNIQUE),
            IndexType.UNIQUE
    );

    public static final Property<Account, String> DISPLAY_NAME = Property.create(
            Account.class,
            String.class,
            "displayName",
            Account::getDisplayName,
            Account::setDisplayName,
            Set.of(PropertyTag.INDEX_GROUP),
            IndexType.BTREE
    );

    public static final Property<Account, String> SESSION_NOTE = Property.create(
            Account.class,
            String.class,
            "sessionNote",
            Account::getSessionNote,
            Account::setSessionNote,
            Set.of(PropertyTag.MEMORY)
    );

    public static final Property<Account, UUID> REFERENCE = Property.create(
            Account.class,
            UUID.class,
            "reference",
            Account::getReference,
            Account::setReference,
            Set.of(PropertyTag.INDEX_GROUP)
    );

    public static final Property<Account, Coordinate> COORDINATE = Property.create(
            Account.class,
            Coordinate.class,
            "coordinate",
            Account::getCoordinate,
            Account::setCoordinate,
            Set.of(),
            new CoordinateConverter()
    );

    public static final Property<Account, Long> BUTTON_CLICKS = Property.create(
            Account.class,
            Long.class,
            "buttonClicks",
            Account::getButtonClicks,
            Account::setButtonClicks,
            Set.of()
    );

    public static final Property<Account, Long> BLOCKS_BROKEN = Property.create(
            Account.class,
            Long.class,
            "blocksBroken",
            Account::getBlocksBroken,
            Account::setBlocksBroken,
            Set.of()
    );
}
```

| Setting | Effect |
| --- | --- |
| `INDEX_UNIQUE` | One owner per non-null indexed value in LOCAL and REDIS. |
| `INDEX_GROUP` | Multiple entity IDs per non-null indexed value in LOCAL and REDIS. |
| `MEMORY` | Keep the property in LOCAL and Redis and omit it from PostgreSQL. Redis can carry the value between JVMs. The Holder's normal cache policies and TTLs apply. |
| `IndexType` | Create the requested PostgreSQL index. Available values are `BTREE`, `HASH`, `GIN`, `GIST`, `BRIN`, and `UNIQUE`. PostgreSQL checks type and operator-class compatibility. |

Use one cache index tag per property. Set `IndexType.UNIQUE` as well when PostgreSQL should enforce the same uniqueness. Give PostgreSQL properties names distinct from the reserved `id`, `revision`, and `tenant` columns. Keep SQL index metadata off `MEMORY` properties.

For example, an account's temporary admin mode can follow a player between servers while its Redis copy is live. If no eligible cache still has the value, PostgreSQL reconstruction uses the entity's normal default. `MEMORY` applies to individual properties across AUTOMATIC, MANUAL, and HYBRID policies. [Cache reconstruction and ownership](Database-Engine/README.md#properties-and-indexes).

### Collection property factories

Add these declarations inside `AccountProperties`. The getters and setters come from the `aliases`, `teamIds`, and `preferences` fields in the `Account` example above.

```java
public static final Property<Account, List<String>> ALIASES = Property.createList(
        Account.class,
        String.class,
        "aliases",
        Account::getAliases,
        Account::setAliases,
        Collections.emptySet()
);

public static final Property<Account, Set<UUID>> TEAM_IDS = Property.createSet(
        Account.class,
        UUID.class,
        "teamIds",
        Account::getTeamIds,
        Account::setTeamIds,
        Collections.emptySet()
);

public static final Property<Account, Map<String, Integer>> PREFERENCES = Property.createMap(
        Account.class,
        String.class,
        Integer.class,
        "preferences",
        Account::getPreferences,
        Account::setPreferences,
        Collections.emptySet()
);
```

In PostgreSQL, `ALIASES` uses `VARCHAR[]`, `TEAM_IDS` uses `UUID[]`, and `PREFERENCES` uses `JSONB`. Keep legacy collection declarations when an existing column must continue using BYTEA. To change an existing column to a typed mapping, migrate its data and column type separately. [PostgreSQL type mappings and limitations](Database-Postgres/README.md#property-mapping).

## Holder registration

```java
package com.example.shop;

import me.trae.foundation.database.api.Database;
import me.trae.foundation.database.api.coherence.CoherenceScope;
import me.trae.foundation.database.api.tenant.TenantScope;
import me.trae.foundation.database.api.tier.Tier;
import me.trae.foundation.database.engine.holder.EntityHolder;

import java.util.Set;

public final class AccountHolder extends EntityHolder<Account> {

    public AccountHolder(final Database database, final Set<Tier> tiers, final TenantScope tenantScope, final CoherenceScope coherenceScope) {
        super(database, Account.class, AccountProperties.class, "accounts", "accounts", tiers, tenantScope, coherenceScope);
    }
}
```

The first `"accounts"` is the cache namespace. The second is the PostgreSQL table name. Each Engine accepts one Holder per entity type, and every registered Holder uses a distinct namespace. Choose tiers and scopes at construction.

| Choice | Use |
| --- | --- |
| `SHARED` | Cooperating instances work with the same backend data through matching namespaces and PostgreSQL table names. |
| `ISOLATED` | Use a nonblank tenant identifier to partition Redis keys and PostgreSQL rows. Redis tenant identifiers exclude colons. |
| `STANDALONE` | LOCAL hits use the JVM's cached state. |
| `DISTRIBUTED` | Assign REDIS for entity-specific Pub/Sub invalidation and Redis-backed validation of LOCAL hits. |

Upgrade the Database modules together and coordinate the rollout across all instances that share a distributed Holder. Targeted publishers send entity events and a namespace signal for bulk reads. A legacy publisher sends only the namespace signal, which a targeted peer ordinarily listens to only during a bulk read. Mixed versions can therefore miss a legacy write's entity invalidation. Keep the Holder namespace, tenant scope, and Redis database setting consistent across cooperating instances. [Redis channel details](Database-Redis/README.md#pubsub-and-tenant-namespaces).

## Storage profiles

Choose one profile and use the same entity and Holder definitions. The examples use `Database` from `me.trae.foundation.database.api`, `DatabaseEngine` from `me.trae.foundation.database.engine`, and the tier and scope imports in `AccountHolder`. For remote profiles, use the settings from [Driver settings](#driver-settings). Run the code in [Entity operations](#entity-operations) after registration. Run that code inside the try-with-resources block for the selected profile. Each remote profile declares the Engine last so Java closes it while its drivers are still open.

### LOCAL only

```java
try (final Database database = new DatabaseEngine("shop")) {
    database.registerHolder(new AccountHolder(database, Set.of(Tier.LOCAL), TenantScope.SHARED, CoherenceScope.STANDALONE));
}
```

### LOCAL and POSTGRES standalone

```java
try (final PostgresDriver postgres = new PostgresDriver(postgresSettings); final Database database = new DatabaseEngine("shop")) {
    postgres.open();

    PostgresStorageProvider.class.cast(database.getStorageProvider(Tier.POSTGRES)).initialize(database, postgres);

    database.registerHolder(new AccountHolder(database, Set.of(Tier.LOCAL, Tier.POSTGRES), TenantScope.ISOLATED, CoherenceScope.STANDALONE));
}
```

### REDIS distributed

Redis is the authoritative tier in this profile. The deployment's Redis persistence policy governs durability.

```java
try (final RedisDriver redis = new RedisDriver(redisSettings); final Database database = new DatabaseEngine("shop")) {
    redis.open();

    RedisStorageProvider.class.cast(database.getStorageProvider(Tier.REDIS)).initialize(database, redis);

    database.registerHolder(new AccountHolder(database, Set.of(Tier.REDIS), TenantScope.ISOLATED, CoherenceScope.DISTRIBUTED));
}
```

### LOCAL, REDIS, and POSTGRES distributed

PostgreSQL holds persistent state. Redis supplies the distributed lease and remote cache. LOCAL holds process-local copies.

```java
try (final PostgresDriver postgres = new PostgresDriver(postgresSettings); final RedisDriver redis = new RedisDriver(redisSettings); final Database database = new DatabaseEngine("shop")) {
    postgres.open();
    redis.open();

    PostgresStorageProvider.class.cast(database.getStorageProvider(Tier.POSTGRES)).initialize(database, postgres);
    RedisStorageProvider.class.cast(database.getStorageProvider(Tier.REDIS)).initialize(database, redis);

    database.registerHolder(new AccountHolder(database, Set.of(Tier.LOCAL, Tier.REDIS, Tier.POSTGRES), TenantScope.ISOLATED, CoherenceScope.DISTRIBUTED));
}
```

Import `PostgresDriver` from `me.trae.foundation.database.postgres.driver` and `PostgresStorageProvider` from `me.trae.foundation.database.postgres.storage`. The Redis counterparts are in `me.trae.foundation.database.redis.driver` and `me.trae.foundation.database.redis.storage`.

## Entity operations

Get the registered Holder and initialize a new entity with its normal setters. The following sequence shows successful calls; handle each failure before continuing with dependent work. Import `Holder` from `me.trae.foundation.database.api.holder` and `Optional`, `Set`, and `UUID` from `java.util`.

```java
final Holder<Account> accounts = database.getHolder(Account.class);
final Account account = new Account(UUID.randomUUID());
final String email = "%s@example.com".formatted(account.getId());

account.setEmail(email);
account.setDisplayName("Alice");
account.setReference(UUID.randomUUID());
account.setSessionNote("Signed in");
account.setCoordinate(new Coordinate(100.0, 64.0, 200.0));

accounts.save(account, () -> System.out.println("Account created"), Throwable::printStackTrace);

final Optional<Account> saved = accounts.findById(account.getId());
final Optional<Account> byEmail = accounts.findByProperty(AccountProperties.EMAIL, email);

accounts.update(account, entity -> {
    entity.setDisplayName("Alice Chen");
    entity.setReference(UUID.randomUUID());
    entity.setCoordinate(new Coordinate(101.0, 64.0, 200.0));
}, () -> System.out.println("Account updated"), Throwable::printStackTrace);

final Set<Account> matches = accounts.findAllByProperty(AccountProperties.DISPLAY_NAME, "Alice Chen");

accounts.delete(account, () -> System.out.println("Account deleted"), Throwable::printStackTrace);
```

| Operation | Use |
| --- | --- |
| `save()` | Create a new entity initialized with ordinary setters. |
| `update()` | Change an existing entity through the supplied mutation consumer. Its UUID identifies the target. |
| `delete()` | Remove the entity identified by its UUID. |
| `findById()` | Retrieve an entity by UUID. |
| `findByProperty()` | Retrieve one exact-value match for a registered property. |
| `findAllByProperty()` | Retrieve exact-value matches as a set. |
| `findByCondition()` | Retrieve the first match for a typed condition on a registered property. |
| `findAllByCondition()` | Retrieve condition matches as an ordered list. |

Holder reads return isolated copies of registered entity state. To persist changes, put every setter call for an existing entity inside the `update()` consumer. The Engine acquires the applicable locks and retrieves the authoritative snapshot. The consumer receives an isolated working copy. The Engine detects changes against the snapshot, applies converters internally, and uses property deltas and revision checks for PostgreSQL updates. It coordinates unique and group indexes and cache synchronization. Reservation recovery reuses the prepared changes so it can retry without executing the consumer again.

An operation can fail because of a PostgreSQL connection issue, a revision conflict, or a constraint violation. You do not need to manually revert the framework's working copy. PostgreSQL and Redis commit independently. A write to PostgreSQL can succeed before a Redis write or publication fails and invokes the failure callback. Keep application side effects out of the mutation consumer because the framework cannot roll them back. Put success-dependent actions in `onSuccess`, and handle reported failures in `onFailure`. Both callbacks run synchronously.

Lookup overloads accept one tier or a set of assigned tiers. A cache-only ID miss raises an exception when the authoritative tier was excluded and absence cannot be confirmed. Property and condition lookups can search cached entries by index or predicate. PostgreSQL-backed `findAllByProperty()` retrieves matches in bulk, batches eligible `MEMORY` value retrieval, and leaves the caches unchanged. For direct storage access, see the lower-level [`Storage` contract](Database-API/README.md#storage-contracts).

For a Holder with a `MANUAL` or `HYBRID` LOCAL cache, use `pin()` with a snapshot returned by that Holder. If the entity is absent from LOCAL and the snapshot has been retired, `pin()` throws `ConcurrentModificationException`. Retrieve a fresh snapshot before retrying. A distributed ID lookup can detect a stale LOCAL entry and return a pinnable Redis replacement. Pinning itself performs no Redis or PostgreSQL I/O, so it cannot discover a change the Holder has yet to observe. [Snapshot replacement verification](TEST.md#focused-snapshot-replacement-recheck).

## Queries

Import `Condition`, `Query`, and `Sort` from `me.trae.foundation.database.api.query`. Pass the registered properties from `AccountProperties`.

```java
final Optional<Account> byEmail = accounts.findByCondition(AccountProperties.EMAIL, Condition.equalTo(email));
final List<Account> aliases = accounts.findAllByCondition(AccountProperties.ALIASES, Condition.containsElement("Alice"));
final List<Account> preferences = accounts.findAllByCondition(AccountProperties.PREFERENCES, Condition.containsKey("notifications"));

final Query<Account> names = Query.create(Account.class).where(AccountProperties.DISPLAY_NAME, Condition.startsWith("Alice")).orWhere(AccountProperties.DISPLAY_NAME, Condition.startsWith("Alex"));
final Query<Account> query = Query.create(Account.class).where(AccountProperties.BUTTON_CLICKS, Condition.greaterThanOrEqualTo(1000L)).where(names).sort(AccountProperties.BUTTON_CLICKS, Sort.DESCENDING).sort(AccountProperties.DISPLAY_NAME, Sort.ASCENDING).limit(100);

final List<Account> matches = accounts.findAllByQuery(query);
final Optional<Account> first = accounts.findByQuery(query);
```

The property, condition, and query methods accept a single `Tier` or a `Set<Tier>`, and default to the assigned tiers. A cache-only query searches the entries currently available in its requested caches. An empty result describes those caches. Use `Condition.isNull()` with a condition method or a bare `null` for an exact-value lookup.

| Requested tier | Query support |
| --- | --- |
| `POSTGRES` | Persistent scalar, native-array, and typed JSONB conditions. PostgreSQL filters, sorts, and limits results before the Engine reconstructs eligible MEMORY values. |
| `LOCAL` | Indexed candidates or an in-process predicate scan, with expiration checks, ordering, and limits. |
| `REDIS` | Indexed candidates with batched reads, or cursor-based iteration over the entity hash. The Engine applies predicates, ordering, and limits. |

When PostgreSQL is requested and can evaluate the query, it determines membership, ordering, and limits. A query filtering or sorting on `MEMORY` uses the requested caches and requires at least one cache tier. For LOCAL and Redis together, Redis supplies the version of any UUID present in both, then the Engine considers LOCAL entries absent from Redis. It applies the result limit after reconciliation. Keep `INDEX_GROUP` and `INDEX_UNIQUE` off list, set, and map properties. [Conditions and shared JSON paths](Database-API/README.md#conditions-and-queries).

## Numerical mutations

`increment` and `decrement` use the current mutation snapshot and the normal synchronous success and failure callbacks. Use a registered `Integer`, `Long`, `Float`, or `Double` property with a non-null current value and amount. Both immediate methods report an unregistered descriptor through `onFailure` before applying a delta. Integer arithmetic rejects overflow. Floating-point arithmetic follows Java rounding and rejects a non-finite result. Zero is a valid amount. A negative amount reverses the operation.

```java
accounts.increment(account, AccountProperties.BUTTON_CLICKS, 1L, () -> System.out.println("Click saved"), Throwable::printStackTrace);
accounts.decrement(account, AccountProperties.BUTTON_CLICKS, 1L, () -> System.out.println("Click removed"), Throwable::printStackTrace);
```

`incrementBuffered` and `decrementBuffered` validate and accumulate deltas in the Holder's JVM. Normal return means the submission was accepted in memory. Reads expose stored values, and the buffer supplies no pending-value view. The Engine attempts a flush with a one-second fixed delay and a constructed `EntityHolder` joins that schedule automatically. Call `registerHolder` when the application also needs lookup via `getHolder`.

The Minecraft block-break event can supply its account to the first method. A Spring Boot controller can supply its response handlers to the second. Choose the immediate operation when the response depends on a backend write. A buffered submission acknowledges local acceptance and can be lost if the JVM exits before the flush.

```java
void onBlockBroken(final Holder<Account> accounts, final Account account) {
    accounts.incrementBuffered(account, AccountProperties.BLOCKS_BROKEN, 1L);
}

void recordClick(final Holder<Account> accounts, final Account account, final Runnable onSuccess, final Consumer<Throwable> onFailure) {
    accounts.increment(account, AccountProperties.BUTTON_CLICKS, 1L, onSuccess, onFailure);
}
```

The Spring example uses `java.util.function.Consumer`. Handle an ambiguous commit before retrying a request. There is no native multi-entity backend batch, automatic idempotent replay, or crash-durable buffer. [Round Seven fix verification](TEST.md#round-seven-fix-verification).

When a flush retains a failure, inspect `getFailedBufferedMutations()` on the concrete `EntityHolder` and independently determine the authoritative outcome. Call `resolveBufferedMutationFailure(id, false)` to restore a confirmed uncommitted delta. Pass `true` for a confirmed committed delta to release it without replay. Later accepted deltas for that ID remain pending until resolution. A failure callback alone leaves the authoritative outcome ambiguous.

## Shutdown

Stop accepting storage work and let outstanding operations finish. Call `database.close()` while the drivers are still open. The Engine stops scheduling, closes admission for buffered submissions and Holder registration, then attempts its final flush. Calls admitted before the registry closes remain eligible to flush. Buffered submissions and Holder registration after admission closes throw `IllegalStateException`. Resolve reported failures before releasing the drivers. Concrete drivers implement `AutoCloseable`. Closing a driver ends its lifecycle. To start again, construct a new Engine and drivers. Redis provider operations release their leases, cancel renewal, and clear thread-local lease state when they finish. LOCAL storage follows the lifecycle of the Holder and its JVM.

Finish shutdown before disposing of the drivers. The Engine flushes buffered mutations before closing registered Holders' coherence connections. It serializes Holder initialization with shutdown. Construction admitted before shutdown finishes registering first. After shutdown closes admission, new construction is rejected before creating PostgreSQL storage or opening a Redis coherence connection. Construct replacement Holders on a fresh Engine. [Unified lifecycle recheck](TEST.md#u-01-shutdown-admission-recheck).

## Troubleshooting

| Symptom | Check |
| --- | --- |
| Storage provider unavailable | Add the provider artifact to the runtime classpath and preserve its service descriptor. |
| Provider is uninitialized | Open its driver and initialize the discovered provider before constructing the Holder. |
| Property could not be registered | Use an accessible public static field, a unique property name, the matching entity class, and one cache index tag. |
| Distributed Holder rejected | Include `Tier.REDIS` and initialize its provider. |
| PostgreSQL operation fails after a restart | Confirm backend readiness and inspect the exception. The advisory-lock path retries class `08` once before it starts the operation. If execution began and the commit is uncertain, check authoritative state before retrying. A pool checkout timeout can also indicate saturation. |
| PostgreSQL tenant scope mismatch | Use the same scope as the existing table or select a table configured for the intended scope. |
| Property cannot be searched using the selected tiers | Use the registered property, select an assigned tier, and verify that the tier can search the property's value. |
| Redis tenant or namespace rejected | Use a nonblank isolated tenant without colons and reserve the `tenant:` prefix for generated namespaces. |

Return to the [Database guide](README.md) or review the [verification results and archive status](TEST.md#latest-verification).
