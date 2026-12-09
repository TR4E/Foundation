<h1 align="center">Database</h1>

<p align="center">Typed entity storage across local memory, Redis, and PostgreSQL, with tenant isolation and distributed coherence.</p>

<p align="center">
  <a href="https://openjdk.org/projects/jdk/25/"><img alt="Java 25" src="https://img.shields.io/badge/Java-25-ED8B00?logo=openjdk&logoColor=white"></a>
  <a href="https://maven.apache.org/"><img alt="Maven" src="https://img.shields.io/badge/Maven-Multi--module-C71A36?logo=apachemaven&logoColor=white"></a>
  <a href="https://www.postgresql.org/"><img alt="PostgreSQL 17" src="https://img.shields.io/badge/PostgreSQL-17-4169E1?logo=postgresql&logoColor=white"></a>
  <a href="https://redis.io/"><img alt="Redis 7" src="https://img.shields.io/badge/Redis-7-DC382D?logo=redis&logoColor=white"></a>
  <a href="TEST.md#latest-verification"><img alt="139 of 139 unified Windows tests passed" src="https://img.shields.io/badge/Windows%20tests-139%2F139-2ea44f"></a>
</p>

Foundation Database gives each `Holder<E>` a typed entity model, a storage policy, and a coherence policy. A Holder can start with in-process storage and use the same CRUD and lookup API with Redis, PostgreSQL, or both. The Engine coordinates cache population, index ownership, and write ordering behind those calls.

Application classes implement the `Entity` interface and own their UUID. The [installation example](INSTALLATION.md#entity) uses a final `id` field, Lombok's generated `getId()`, and UUID-only equality.

## At a glance

| Verification result | Outcome |
| --- | --- |
| Focused typed queries | **8/8** distinct checks passed across PostgreSQL 17, Redis 7, and LOCAL. The mixed-tier query used one PostgreSQL checkout and one Redis bulk read. [Focused results](TEST.md#focused-query-verification) |
| Focused PostgreSQL property storage | **4/4** passed on PostgreSQL 17. Coverage includes the new factories, native arrays, JSONB round-trips, and legacy BYTEA compatibility. [Focused results](TEST.md#focused-postgresql-property-storage) |
| Windows Unified, historical rubric | **700/700** across Rounds One through Seven. **139/139** historical cases and **16/16** reconstruction cases passed. |
| Windows Ultimate, historical rubric | **100/100**, with **11/11** categories passed. The **180.095-second** soak completed **90,000** calls and reconciled **18,000** committed increments with zero errors. |
| Latest focused targeted Redis coherence | **100/100** across **16/16** checks. The **19.609-second** follow-up verified concurrent pinning and pruning, lifecycle cleanup, and a **50%** delivery reduction in the matched broadcast comparison. |
| Earlier focused snapshot replacement recheck | **4/4** passed in **13.766 seconds**. The fresh-snapshot pinning defect was resolved, with zero Redis commands or PostgreSQL checkouts during pinning. |
| PostgreSQL restart and lifecycle recheck | **50/50** abrupt restarts and **100/100** lifecycle cycles passed. |
| Numerical mutation replay | **117,301,440** reconciled submissions across 36 workload phases, including the 100-million-call run. |
| Native Ubuntu Ultimate, previous revision | **100/100**, with **14,490,047** successful workload calls, including **14,400,000** successful operations in the eight-hour soak. Zero failures were reported. |

The Unified and Ultimate scores belong to previous revisions. The targeted-coherence revision has passed the focused Windows checks, with no production defect confirmed in that scope. Full campaign and native Ubuntu verification for this revision remain pending. [Latest verification and evidence status](TEST.md#latest-verification) · [Historical verification evidence](TEST.md#verification-evidence) · [Installation guide](INSTALLATION.md).

## Contents

<details>
<summary>On this page</summary>

- [Modules](#modules)
- [Architecture](#architecture)
- [Features](#features)
- [Quick start](#quick-start)
- [Performance](#performance)
- [Installation and build](#installation-and-build)

</details>

## Modules

| Module | Purpose |
| --- | --- |
| [Database-API](Database-API/README.md) | Typed entity, Holder, property, converter, storage, and provider contracts |
| [Database-Local](Database-Local/README.md) | In-process storage with concurrent maps, conditional ownership operations, and group indexes |
| [Database-Redis](Database-Redis/README.md) | Remote entity storage, atomic index operations, distributed leases, and Pub/Sub |
| [Database-Postgres](Database-Postgres/README.md) | Pooled PostgreSQL persistence, generated schema and indexes, revision checks, and advisory locks |
| [Database-Concurrency](Database-Concurrency/README.md) | Reusable per-key locks, request coalescing, distributed lock contracts, and backpressure |
| [Database-Engine](Database-Engine/README.md) | Holder registration, property reflection, index ownership, tier orchestration, and recovery |

`Database` is the Maven aggregator. Applications add `Database-Engine` and the storage libraries they use. The Engine depends on API and Concurrency. Each storage library implements API contracts, and Redis uses the distributed lock abstraction from Concurrency. Java's `ServiceLoader` discovers the storage providers on the Engine's classpath.

## Architecture

| Decision | Behavior |
| --- | --- |
| Storage tiers | A Holder selects a nonempty combination of `LOCAL`, `REDIS`, and `POSTGRES`. The authoritative tier is POSTGRES when present, otherwise REDIS, otherwise LOCAL. |
| Read path | ID reads prefer LOCAL, then REDIS, then POSTGRES. A fetch from a later tier can populate earlier requested cache tiers. Distributed LOCAL hits are validated against Redis. |
| Write path | Writes follow POSTGRES, REDIS, LOCAL order across the assigned tiers, starting at the authoritative tier. Persistent writes evict cache copies ahead of the database mutation. |
| Tenant scope | `SHARED` uses a common backend namespace or table. `ISOLATED` applies a Redis tenant prefix and a PostgreSQL tenant key and filter. LOCAL stores are scoped to the Holder's storage instances. |
| Coherence scope | `STANDALONE` serves LOCAL hits directly. `DISTRIBUTED` uses Redis entity-specific subscriptions and a temporary namespace subscription for bulk reads that return pinnable snapshots. |

## Features

### Reads and indexes

Matching in-flight ID reads coalesce by entity ID and requested tier set, reducing duplicate fetches during a cache stampede. LOCAL indexes use hash maps with average O(1) key lookup. Group reads also enumerate and verify their matching entities. PostgreSQL-backed group reads fetch matches together and reconstruct eligible `MEMORY` values in batches. The verified 32-match lookup went from 33 PostgreSQL checkouts to one. Unique and group indexes use converter-derived values when configured, including content-based LOCAL equality for byte arrays. Redis uses atomic conditional ownership and set operations. [Bulk retrieval verification](TEST.md#windows-cache-and-bulk-retrieval-campaign).

Distributed cache notifications reach Holders subscribed to the affected entity. Interest tracks active reads, cached entries, pins, and live pinnable snapshots across cache policies. After a missed invalidation, a distributed ID read checks Redis before serving a LOCAL hit and discards a detected stale entry. A verified replacement can be pinned on an eligible Holder without backend I/O. [Targeted coherence verification](TEST.md#targeted-redis-coherence).

`Query.create(Entity.class)` starts an immutable query with typed conditions, AND and OR groups, ordered sorts, and an optional integer limit. PostgreSQL evaluates persisted conditions in SQL. Explicit LOCAL and Redis lookups search the entries currently available in those tiers. Redis uses indexed candidates where possible and scans the holder's hash in cursor pages for other queries. [Query examples and tier capabilities](INSTALLATION.md#queries).

### Writes and recovery

Coordinated fetches and mutations use per-entity locks inside a Holder. With Redis assigned, those operations also acquire a token-owned lease with automatic renewal. Redis scripts fence guarded writes using the active token. When both PostgreSQL and Redis are assigned, PostgreSQL advisory locking wraps the Redis lease. Persistent updates apply property deltas and verify the expected revision. PostgreSQL retries a connection-class failure once if the advisory-lock operation has yet to enter its supplier. Once the supplier starts, the failure is returned without replay. [Recovery verification](TEST.md#postgresql-recovery-and-lifecycle).

The Engine attempts to roll back new unique reservations when a persistent write fails. On a recoverable Redis conflict, it checks the reservation owner and conditionally removes stale ownership before a bounded retry. It retains a prepared update so reservation recovery can finish without replaying application code. Tests cover expired leases, interrupted writes, and a process crash after the PostgreSQL commit.

### Mapping and lifecycle

Properties declare field access, index tags, and optional `ValueConverter<Value, Stored>` mappings. `Property.createList`, `createSet`, and `createMap` also declare collection component types. UUID fields use native PostgreSQL and Redis support. The Engine copies registered entity state at Holder boundaries, recursively compares supported nested values, and round-trips converted values to isolate mutable state. `MEMORY` excludes a property from PostgreSQL and lets Redis share it between JVMs. Cache copies follow the Holder's normal expiration and pinning rules. [Property declarations](INSTALLATION.md#property-declarations).

PostgreSQL generates tables, columns, and requested indexes from the property definitions, using jOOQ and HikariCP. Typed scalar lists and sets use native arrays. Supported custom objects, typed maps, and lists and sets with supported complex elements use JSONB. Legacy collection declarations retain BYTEA storage. Redis stores entity metadata through Kryo and uses Lettuce for commands and Pub/Sub. The application opens the drivers and closes the Engine before closing them. The corrected lifecycle fixture verifies that ordering and checks backend resource baselines after each cycle. [PostgreSQL property mappings](Database-Postgres/README.md#property-mapping).

## Quick start

The example uses the LOCAL profile and the `Account`, `AccountProperties`, `Coordinate`, and `AccountHolder` types from the [installation guide](INSTALLATION.md#entities-and-properties). Include `Database-Engine` and `Database-Local` on the application classpath.

```java
try (final Database database = new DatabaseEngine("shop")) {
    database.registerHolder(new AccountHolder(database, Set.of(Tier.LOCAL), TenantScope.SHARED, CoherenceScope.STANDALONE));

    final Holder<Account> accounts = database.getHolder(Account.class);
    final Account account = new Account(UUID.randomUUID());

    account.setEmail("alice@example.com");
    account.setDisplayName("Alice");
    account.setReference(UUID.randomUUID());

    accounts.save(account, () -> System.out.println("Account created"), Throwable::printStackTrace);

    final Optional<Account> saved = accounts.findById(account.getId());
    final Optional<Account> byEmail = accounts.findByProperty(AccountProperties.EMAIL, "alice@example.com");

    accounts.update(account, entity -> {
        entity.setDisplayName("Alice Chen");
        entity.setCoordinate(new Coordinate(100.0, 64.0, 200.0));
    }, () -> System.out.println("Account updated"), Throwable::printStackTrace);

    accounts.delete(account, () -> System.out.println("Account deleted"), Throwable::printStackTrace);
}
```

The example illustrates the success path. Handle a reported failure before continuing with dependent work. Use ordinary setters to initialize a new entity before `save()`. For an existing entity, put all changes inside the `update()` consumer. `findById()`, `findByProperty()`, and `findAllByProperty()` return isolated copies of registered entity state. `delete()` removes the entity identified by its UUID.

The application defines entities, properties, and any custom converters, initializes providers, registers Holders, handles callbacks, and closes its drivers. The Holder handles conversion, copying, locks, revisions, indexes, and cache coordination. It loads the current authoritative snapshot and supplies the working copy to the mutation consumer. Put success-dependent side effects in the success callback. The [operation guide](INSTALLATION.md#entity-operations) explains failure handling and persistence across backends.

## Performance

| Workload and round | Measured throughput |
| --- | ---: |
| LOCAL Holder ID reads, round-four historical peak at 100 workers | 29,078,353 ops/sec |
| Distributed warm ID reads, round-three historical 1,000-worker burst | 136,632 ops/sec |
| Distributed warm ID reads, round-four original 1,000-worker burst | 70,016 ops/sec |
| Distributed warm ID reads, round-five controlled R4 median at 1,000 workers | 90,074.70 ops/sec |
| Distributed warm ID reads, round-five highest individual R4 run at 1,000 workers | 113,408.78 ops/sec |
| Distributed warm ID reads, earlier Windows recovery recheck median at 1,000 workers | 161,441.95 ops/sec |
| Distributed mixed workload, earlier Windows recovery recheck Ultimate soak | 499.76 ops/sec |
| Distributed warm ID reads, Windows cache campaign Unified median at 1,000 workers | 133,173.98 ops/sec |
| Distributed mixed workload, Windows cache campaign Ultimate 180-second soak | 499.74 ops/sec |

The round-five comparison used repeated, interleaved measurements of about five seconds. The original 1,000-worker bursts lasted tens of milliseconds. The longer measurements and raw distributions provide a more reliable basis for comparison, and the historical slowdown did not reproduce. R4's one-worker median was lower, and it allocated more per call at both worker counts. The controlled runs completed **4,764,721 measured calls with zero errors**, with **887,850 warm-up calls** recorded separately. [Controlled comparison and raw data](TEST.md#round-five-controlled-warm-read-comparison).

The historical round-four and round-five campaigns ran on a development PC using Docker Desktop with four container CPUs, 7.76 GiB of container memory, and up to eight pooled PostgreSQL connections across two Engines. Round four's original matrix covered 580,000 calls across 48 phases with zero errors. Its sampled JVM heap peak was 164.38 MiB. The round-five comparison sampled 181.65 MiB peak heap. The later Windows Unified read windows and rate-limited Ultimate soak exercised different workloads. [Post-fix measurements and limits](TEST.md#post-fix-performance). [Historical results](TEST.md#benchmark-results) · [Round-five resource measurements](TEST.md#round-five-retention-and-resource-lifecycle).

## Installation and build

See [INSTALLATION.md](INSTALLATION.md) for Maven dependencies, provider settings, storage profiles, and shutdown. Build the Database reactor with JDK 25 from the repository root.

```shell
mvn -f Database/pom.xml install
```

Read [TEST.md](TEST.md) for reproducible verification and raw results, or return to [Foundation](../README.md).
