<h1 align="center">Database</h1>

<p align="center">Typed entity storage across local memory, Redis, and PostgreSQL, with tenant isolation and distributed coherence.</p>

<p align="center">
  <a href="https://openjdk.org/projects/jdk/25/"><img alt="Java 25" src="https://img.shields.io/badge/Java-25-ED8B00?logo=openjdk&logoColor=white"></a>
  <a href="https://maven.apache.org/"><img alt="Maven" src="https://img.shields.io/badge/Maven-Multi--module-C71A36?logo=apachemaven&logoColor=white"></a>
  <a href="https://www.postgresql.org/"><img alt="PostgreSQL 17" src="https://img.shields.io/badge/PostgreSQL-17-4169E1?logo=postgresql&logoColor=white"></a>
  <a href="https://redis.io/"><img alt="Redis 7" src="https://img.shields.io/badge/Redis-7-DC382D?logo=redis&logoColor=white"></a>
  <a href="TEST.md#unified-rounds-17-recheck"><img alt="139 of 139 unified tests passed" src="https://img.shields.io/badge/Tests-139%2F139-2ea44f"></a>
</p>

Foundation Database gives each `Holder<E>` a typed entity model, a storage policy, and a coherence policy. A Holder can start with in-process storage and use the same CRUD and lookup API with Redis, PostgreSQL, or both. The Engine coordinates cache population, index ownership, and write ordering behind those calls.

Application classes implement the `Entity` interface and own their UUID. The [installation example](INSTALLATION.md#entity) uses a final `id` field, Lombok's generated `getId()`, and UUID-only equality.

## At a glance

| Verification result | Outcome |
| --- | --- |
| Historical technical score | **100/100 (10/10)** in Rounds Four and Five |
| Historical unified recheck | **690.90/700** under the earlier rubric, which included historical source preservation. |
| Unified automated tests | **139/139 passed**, including the original U-01 case and two shutdown ordering regressions. |
| Module assessments | **10/10** for each of the six modules |
| Round-five defects and resource leaks | **0** newly confirmed production defects, **0** confirmed leaks within the tested duration |
| Controlled warm-read comparison | **4,764,721** measured calls, **0** errors, up to **1,000** concurrent workers |
| Retention and cleanup | **20** entity churn cycles and **10** initialization and shutdown cycles |

Round five added concurrent mutation, backend interruption, profiling, and retention evidence without changing production code during the campaign. The scores cover the verified technical rubric and tested release criteria. [Full test and benchmark evidence](TEST.md#verification-evidence) · [Installation guide](INSTALLATION.md).

Round Seven verifies immediate and buffered numerical mutations. The first attempt scored **70/100** after reproducing four defects, including silent loss of accepted deltas. The repeat scored **100/100** under the same numerical rubric, passed all 136 tests, and reconciled the **100-million-call** workload across all 2,000 entities. The numerical release gate passed within the tested scope. [Fix verification](TEST.md#round-seven-fix-verification) · [Original failed attempt](TEST.md#round-seven-numerical-mutations) · [Numerical mutation usage](INSTALLATION.md#numerical-mutations).

The unified recheck passed the local release gate and raised the assessment from **626.36/700 to 690.90/700** under the rubric in use at the time. A closed Engine now rejects Holder construction before it creates PostgreSQL storage or opens a Redis subscription. All **117,301,440** numerical submissions reconciled again. Current unified runs score executable verification and report historical source preservation separately. [Current scoring](TEST.md#current-unified-scoring) · [Unified recheck and raw evidence](TEST.md#unified-rounds-17-recheck) · [Prior unified result](TEST.md#unified-rounds-17-verification).

A separate reconstruction of the Round One and Two requirements passed **106/106 tests** and scored **91.67/100 for each round**. All correctness and reliability criteria passed. One run of the 1,000-worker indexed-update workload missed the zero-error stress criterion. The diagnostic repeat completed without errors. [Independent replacement criteria and results](TEST.md#reconstructed-round-one-and-round-two-verification).

Both platform launchers live in the Database module root and run the same checked-in verification plans, Java classes, and scoring scripts. The Windows launcher uses the current working tree. Ubuntu resolves the repository default branch or a published ref selected by the caller. The Windows verification passed all 139 unified cases and 16 additional reconstruction cases. Both reconstruction suites met all 12 replacement criteria on that run. [Windows launcher](run-database-docker.ps1) · [Ubuntu launcher](run-database-ubuntu.sh) · [Shared runner verification](TEST.md#shared-runner-verification) · [Platform commands and evidence layout](TEST.md#reproducing-tests).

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

| Workload and round | Measured throughput |
| --- | ---: |
| LOCAL Holder ID reads, round-four historical peak at 100 workers | 29,078,353 ops/sec |
| Distributed warm ID reads, round-three historical 1,000-worker burst | 136,632 ops/sec |
| Distributed warm ID reads, round-four original 1,000-worker burst | 70,016 ops/sec |
| Distributed warm ID reads, round-five controlled R4 median at 1,000 workers | 90,074.70 ops/sec |
| Distributed warm ID reads, round-five highest individual R4 run at 1,000 workers | 113,408.78 ops/sec |

The round-five comparison used repeated, interleaved measurements of about five seconds. The original 1,000-worker bursts lasted tens of milliseconds. The longer measurements and raw distributions provide a more reliable basis for comparison, and the historical slowdown did not reproduce. R4's one-worker median was lower, and it allocated more per call at both worker counts. The controlled runs completed **4,764,721 measured calls with zero errors**, with **887,850 warm-up calls** recorded separately. [Controlled comparison and raw data](TEST.md#round-five-controlled-warm-read-comparison).

Both campaigns ran on a development PC using Docker Desktop with four container CPUs, 7.76 GiB of container memory, and up to eight pooled PostgreSQL connections across two Engines. Round four's original matrix covered 580,000 calls across 48 phases with zero errors. Its sampled JVM heap peak was 164.38 MiB. The round-five comparison sampled 181.65 MiB peak heap. These are bounded, workload-specific results. [Historical results](TEST.md#benchmark-results) · [Round-five resource measurements](TEST.md#round-five-retention-and-resource-lifecycle).

## Installation and build

See [INSTALLATION.md](INSTALLATION.md) for Maven dependencies, provider settings, storage profiles, and shutdown. Build the Database reactor with JDK 25 from the repository root.

```shell
mvn -f Database/pom.xml install
```

Read [TEST.md](TEST.md) for reproducible verification and raw results, or return to [Foundation](../README.md).
