<h1 align="center">Database</h1>

<p align="center">Typed entity storage across local memory, Redis, and PostgreSQL, with tenant isolation and distributed coherence.</p>

<p align="center">
  <a href="https://openjdk.org/projects/jdk/25/"><img alt="Java 25" src="https://img.shields.io/badge/Java-25-ED8B00?logo=openjdk&logoColor=white"></a>
  <a href="https://maven.apache.org/"><img alt="Maven" src="https://img.shields.io/badge/Maven-Multi--module-C71A36?logo=apachemaven&logoColor=white"></a>
  <a href="https://www.postgresql.org/"><img alt="PostgreSQL 17" src="https://img.shields.io/badge/PostgreSQL-17-4169E1?logo=postgresql&logoColor=white"></a>
  <a href="https://redis.io/"><img alt="Redis 7" src="https://img.shields.io/badge/Redis-7-DC382D?logo=redis&logoColor=white"></a>
  <a href="TEST.md"><img alt="86 tests passed" src="https://img.shields.io/badge/Tests-86%2F86-44cc11"></a>
</p>

Foundation Database gives each `Holder<E>` a typed entity model, a storage policy, and a coherence policy. A Holder can start with in-process storage and use the same CRUD and lookup API with Redis, PostgreSQL, or both. The Engine coordinates cache population, index ownership, and write ordering behind those calls.

## At a glance

| Round-four result | Verified outcome |
| --- | --- |
| Technical score | **100/100 (10/10)** |
| Automated tests | **86/86 passed (100%)** |
| Module assessments | **10/10** for all six modules |
| Confirmed remaining defects | **0** within the tested scope |
| Known release blockers | **0** within the tested scope |
| Benchmark workload | **580,000 operations**, **48 phases**, **0 errors** |
| Peak worker count | **1,000** concurrent workers |

[Read the testing and benchmark evidence](TEST.md) or [install Database](INSTALLATION.md).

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
| Coherence scope | `STANDALONE` serves LOCAL cache hits directly. `DISTRIBUTED` requires Redis and enables peer invalidation through Pub/Sub. |

## Features

### Reads and indexes

Matching in-flight ID reads coalesce by entity ID and requested tier set, reducing duplicate fetches during a cache stampede. LOCAL indexes use hash maps with average O(1) key lookup. Group reads also enumerate and verify their matching entities. Unique and group indexes use converter-derived values when configured, including content-based LOCAL equality for byte arrays. Redis uses atomic conditional ownership and set operations.

Distributed cache notifications evict LOCAL entities and their index entries. If a peer misses an invalidation, a subsequent distributed ID read checks Redis before serving a LOCAL hit and discards the LOCAL entry when it detects a mismatch. [See the tested invalidation scenarios](TEST.md#verified-reliability).

### Writes and recovery

Coordinated fetches and mutations use per-entity locks inside a Holder. With Redis assigned, those operations also acquire a token-owned lease with automatic renewal. Redis scripts fence guarded writes using the active token. When both PostgreSQL and Redis are assigned, PostgreSQL advisory locking wraps the Redis lease. Persistent updates apply property deltas and verify the expected revision.

The Engine attempts to roll back new unique reservations when a persistent write fails. On a recoverable Redis conflict, it checks the reservation owner and conditionally removes stale ownership before a bounded retry. It retains a prepared update so reservation recovery can finish without replaying application code. Tests cover expired leases, interrupted writes, and a process crash after the PostgreSQL commit.

### Mapping and lifecycle

Properties declare field access, index tags, and optional `ValueConverter<Value, Stored>` mappings. UUID fields use native PostgreSQL and Redis support. For custom values, the framework applies property converters internally. The Engine copies registered entity state at Holder boundaries, recursively compares supported nested values, and round-trips converted values to isolate mutable state. `MEMORY` properties live in assigned cache tiers and stay outside the PostgreSQL schema and persistent deltas.

PostgreSQL generates tables, columns, and requested indexes from the property definitions, using jOOQ and HikariCP. Redis stores entity metadata through Kryo and uses Lettuce for commands and Pub/Sub. The application opens and closes the drivers. The suite verifies backend reconnection, restart recovery, and resource cleanup.

## Quick start

The example uses the LOCAL profile and the `Account`, `AccountProperties`, `Coordinate`, and `AccountHolder` types from the [installation guide](INSTALLATION.md#entities-and-properties). Include `Database-Engine` and `Database-Local` on the application classpath.

```java
final Database database = new DatabaseEngine("shop");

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
```

Use ordinary setters to initialize a new entity before `save()`. For an existing entity, put all changes inside the `update()` consumer. `findById()`, `findByProperty()`, and `findAllByProperty()` return isolated copies of registered entity state. `delete()` removes the entity identified by its UUID.

The application defines entities, properties, and any custom converters, initializes providers, registers Holders, handles callbacks, and closes its drivers. The Holder handles conversion, copying, locks, revisions, indexes, and cache coordination. It loads the current authoritative snapshot and supplies the working copy to the mutation consumer. Put success-dependent side effects in the success callback. The [operation guide](INSTALLATION.md#entity-operations) explains failure handling and persistence across backends.

## Performance

| Measurement | Result |
| --- | ---: |
| Latest distributed warm ID reads, 1,000 workers | 70,016 ops/sec |
| Historical peak distributed warm ID reads, round three at 1,000 workers | 136,632 ops/sec |
| Round-four benchmark calls | 580,000 |
| Round-four benchmark phases | 48 |
| Round-four operation errors | 0 |
| Round-four peak sampled JVM heap | 164.38 MiB |

These are short measurements from a development PC running Docker Desktop with four container CPUs, 7.76 GiB of container memory, and up to eight pooled PostgreSQL connections across two engines. At 1,000 workers, the latest warm reads used zero PostgreSQL connections, while cold reads nearly filled both pools. The [benchmark results](TEST.md#benchmark-results) include latency, pool utilization, and run-to-run comparisons.

## Installation and build

See [INSTALLATION.md](INSTALLATION.md) for Maven dependencies, provider settings, storage profiles, and shutdown. Build the Database reactor with JDK 25 from the repository root.

```shell
mvn -f Database/pom.xml install
```

Read [TEST.md](TEST.md) for reproducible verification and raw results, or return to [Foundation](../README.md).
