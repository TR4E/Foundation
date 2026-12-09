<h1 align="center">Database-Postgres</h1>

<p align="center">Revisioned PostgreSQL persistence with generated schema, tenant-aware queries, and pooled connections.</p>

<p align="center">
  <a href="https://openjdk.org/projects/jdk/25/"><img alt="Java 25" src="https://img.shields.io/badge/Java-25-ED8B00?logo=openjdk&logoColor=white"></a>
  <a href="https://maven.apache.org/"><img alt="Maven" src="https://img.shields.io/badge/Maven-Library-C71A36?logo=apachemaven&logoColor=white"></a>
  <a href="https://www.postgresql.org/"><img alt="PostgreSQL 17" src="https://img.shields.io/badge/PostgreSQL-17-4169E1?logo=postgresql&logoColor=white"></a>
</p>

Database-Postgres supplies the POSTGRES tier. When a Holder assigns it, PostgreSQL is authoritative for persistent fields. jOOQ builds SQL and decodes records, the PostgreSQL JDBC driver connects to the server, and HikariCP manages the connection pool.

## Contents

<details>
<summary>On this page</summary>

- [At a glance](#at-a-glance)
- [Schema and indexes](#schema-and-indexes)
- [Property mapping](#property-mapping)
- [Queries](#queries)
- [Persistence and concurrency](#persistence-and-concurrency)
- [Driver lifecycle](#driver-lifecycle)
- [Usage](#usage)
- [Benchmark results](#benchmark-results)
- [Installation and build](#installation-and-build)

</details>

## At a glance

| Class | Responsibility |
| --- | --- |
| [`PostgresDriver`](src/main/java/me/trae/foundation/database/postgres/driver/PostgresDriver.java) | Configures HikariCP and exposes the jOOQ context. |
| [`PostgresStorageProvider`](src/main/java/me/trae/foundation/database/postgres/storage/PostgresStorageProvider.java) | Creates `PersistentStorage` using the configured database, tenant, and entity metadata. |
| [`PostgresSchema`](src/main/java/me/trae/foundation/database/postgres/schema/PostgresSchema.java) | Builds schema metadata, table and index DDL, and entity encoding and decoding. |
| [`PostgresStorage`](src/main/java/me/trae/foundation/database/postgres/storage/PostgresStorage.java) | Implements CRUD, transactional batch inserts, property searches, and revision-checked writes. |
| [`PostgresType`](src/main/java/me/trae/foundation/database/postgres/type/PostgresType.java) | Maps declared Java types to SQL field types and handles native array, JSONB, and legacy BYTEA encoding. |

## Schema and indexes

The provider uses the `public` schema and lowercases the configured table name. Initialization runs in a transaction under a schema advisory lock. It creates the table, verifies the tenancy layout and primary key, adds missing property columns, and creates requested indexes with deterministic names.

| Tenant scope | Layout |
| --- | --- |
| `SHARED` | Primary key `id` and no tenant column. |
| `ISOLATED` | Primary key `(tenant, id)` and tenant filters on reads, writes, and searches. |

SQL index types are `BTREE`, `HASH`, `GIN`, `GIST`, `BRIN`, and `UNIQUE`. In isolated tables, B-tree and unique indexes include the tenant column. PostgreSQL validates the access method and the field's operator class. The schema uses `id`, `revision`, and, when applicable, `tenant` as reserved fields.

## Property mapping

The schema resolves the declared stored Java type through `PostgresType`.

| Java type | SQL mapping |
| --- | --- |
| `UUID` | Native `UUID` |
| `String`, enums | `VARCHAR`, with enums stored by name |
| `boolean`, `Boolean` | `BOOLEAN` |
| `byte`, `short`, and their wrappers | `SMALLINT` |
| `int`, `long`, and their wrappers | `INTEGER`, `BIGINT` |
| `float`, `double`, and their wrappers | `REAL`, `DOUBLE PRECISION` |
| `BigDecimal`, `BigInteger` | `DECIMAL` |
| `Instant`, `OffsetDateTime` | `TIMESTAMP WITH TIME ZONE` |
| `LocalDate`, `LocalTime`, `LocalDateTime` | `DATE`, `TIME`, `TIMESTAMP` |
| `byte[]` | `BYTEA` |
| Legacy `List`, `Set`, and `Map` declarations made with `Property.create` | `BYTEA` via Kryo |
| `Property.createList` and `Property.createSet` for the scalar types listed above, excluding `byte[]` | Native arrays of the corresponding SQL type |
| `Property.createList` and `Property.createSet` for supported complex elements | `JSONB` arrays |
| `Property.createMap` | `JSONB` array of key-value pairs |
| Supported custom objects declared with `Property.create` | `JSONB` |

The typed factories take the element class or the key and value classes explicitly. `byte[]` elements use JSONB. PostgreSQL stores timestamps with time zone by instant, so `OffsetDateTime` array elements may read back with a different offset. [Factory declaration examples](../INSTALLATION.md#collection-property-factories).

Lists, sets, and maps decode as `ArrayList`, `LinkedHashSet`, and `LinkedHashMap`. A legacy declaration must accept its decoded implementation. The JSONB map format preserves declared key types, including keys represented as JSON objects. JSONB custom types must be concrete types Jackson can serialize and deserialize, such as records and compatible Java beans. Use a concrete class to model nested generic values. See the [Engine copying requirements](../Database-Engine/README.md#properties-and-indexes) for custom objects.

Initialization checks each property column's PostgreSQL base type. Existing legacy declarations keep reading and writing `BYTEA`. Changing a `BYTEA` declaration to a typed factory requires a separate data migration. Initialization fails on a type mismatch and rolls back schema changes made in that transaction.

The schema chooses the converter's stored type when a property has a `ValueConverter` and applies it in both directions. For example, the [Coordinate property](../INSTALLATION.md#property-declarations) uses `VARCHAR` via its converter, while `REFERENCE` uses native `UUID`. `MEMORY` fields stay outside the schema and persistent changes. A MEMORY-only update leaves the persisted row and revision unchanged.

## Queries

PostgreSQL uses bound values, native scalar comparisons, array containment and overlap, and JSONB operators. List equality compares the whole array. Set equality ignores insertion order. Map equality compares sorted JSONB entry pairs, preserving how many times each pair occurs under PostgreSQL comparison. For example, two decimal keys with different scales can compare equal and still contribute two entries. `containsEntry` checks the key and value in the same stored pair. Legacy Kryo BYTEA collections support only `isNull` and `isNotNull` through the query API.

Use a path such as `Condition.field(Integer.class, Condition.greaterThanOrEqualTo(10), "statistics", "score")` against a custom JSONB object property. The path segments are passed as a bound array. At a path, `isNull` matches an explicit JSON null, and `isNotNull` matches an existing non-null field. A missing path matches neither. Ranges within JSON paths support numbers and strings. Other scalar path comparisons use the declared JSON representation.

PostgreSQL paths address the stored JSONB produced by the shared Database-API mapper. LOCAL and Redis use the same mappings when evaluating paths. A converter-backed property supports PostgreSQL paths when its stored type maps to JSONB. Existing typed map entries retain their `[key, value]` array representation. [Shared JSON path semantics](../Database-API/README.md#conditions-and-queries).

Filtering, sorting and limits run in PostgreSQL under the existing tenant predicate. A positive query limit emits SQL `LIMIT`. An unbounded query omits it. Explicit POSTGRES-only queries return persisted values, and multi-tier PostgreSQL queries can reconstruct available `MEMORY` values in batches after filtering. PostgreSQL rejects ordering on converted properties. String comparisons and ordering use PostgreSQL's `C` collation. [Condition semantics](../Database-API/README.md#conditions-and-queries) · [Focused verification](../TEST.md#focused-query-verification).

## Persistence and concurrency

`save` issues an insert. `saveAll` executes the insert batch in one transaction, while `deleteAll` submits one scoped delete. Revision snapshots pair a decoded entity with its revision, starting at 1. Revision-checked updates send the named field changes, advance the revision, and report whether the expected row matched. Deletes can also check the expected revision.

The Engine uses PostgreSQL's `findAllBy` for persistent group lookups when POSTGRES is requested. One query retrieves the matching rows. If eligible `MEMORY` fields need reconstruction, the Engine batches those reads through cache stores. The 32-match regression measured one PostgreSQL checkout across all tiers, down from 33. The same single-checkout path passed with up to 2,500 matches. The targeted-coherence recheck confirmed one checkout for 12 matches while the Engine subscribed to the returned IDs in a batch. [Historical bulk retrieval evidence](../TEST.md#windows-cache-and-bulk-retrieval-campaign) · [Targeted recheck](../TEST.md#targeted-redis-coherence).

`PersistentStorage.execute` acquires a session advisory lock keyed by schema, table, tenant scope, and entity UUID. It reuses the leased connection within the operation and releases the lock before returning the connection to the pool. The Engine uses this lock around Redis-coordinated operations when both tiers are present. PostgreSQL supplies transaction and revision guarantees for its own writes. The Engine reconciles caches and reservations across backends. A Redis failure can follow a committed PostgreSQL write because the backends commit independently.

The advisory-lock path evicts a connection when lock acquisition fails. It retries at most once for SQLSTATE class `08` before invoking the supplier. Once the supplier starts, failures propagate without replay, including when a commit outcome is ambiguous. The change applies to `PostgresStorage.execute`. Verify backend readiness and handle checkout timeouts separately. [Recovery verification](../TEST.md#postgresql-recovery-and-lifecycle).

## Driver lifecycle

Create a `PostgresDriver` with `PostgresSettings`, call `open()`, then initialize the discovered provider. Close the Engine first so its final flush can still use the driver. Closing the driver then releases its HikariCP pool. The tests verify connection replacement, pool exhaustion and recovery, and successful reads and writes after a PostgreSQL restart. Round five observed a delete waiting for an update's advisory lock and verified indexed mutations after three targeted PostgreSQL session interruptions paired with Redis reconnects. A separate steady workload checked PostgreSQL directly and found 2,000 entities and all 1,401 acknowledged increments. [Round-five test cases](../TEST.md#round-five-integration-tests) · [Steady-state evidence](../TEST.md#steady-state-memory-retention).

The reconstructed suites hold all four pool connections deliberately and verify that a Holder update fails before its mutation consumer runs. The original PostgreSQL row and Redis index owner survive the rejection. The next update commits after the pool recovers. The reconstructed benchmark also reports the first-run saturation and the clean diagnostic repeat separately. [Pool and benchmark evidence](../TEST.md#performance-and-resource-observations).

The post-fix Windows harness passed 50 abrupt PostgreSQL restarts using separate reader and writer pools and verified committed rows, revisions, and Redis indexes after each restart. The Windows Unified create burst still encountered pool checkout saturation. Both variants reproduced the timeout in a separate comparison. [Restart and lifecycle results](../TEST.md#postgresql-recovery-and-lifecycle) · [Windows performance comparison](../TEST.md#post-fix-performance).

## Numerical delta persistence

The Engine coalesces buffered deltas per entity and submits changed persistent properties through the existing revision-checked update. Each successful changed entity write advances its revision. A later cache reconciliation or publication failure can leave the PostgreSQL commit intact. Determine the PostgreSQL outcome independently before restoring a failed buffer. [Round Seven recovery and benchmark evidence](../TEST.md#round-seven-fix-verification).

The repeat reconciled 100,000 deferred submissions with 24 PostgreSQL row updates. It also independently checked PostgreSQL state before retrying the delta retained during a disposable backend outage. [Persistence evidence](../Database-Engine/src/test/round7/recheck/csv/persistence.csv) · [Outage evidence](../Database-Engine/src/test/round7/recheck/csv/outages.csv).

## Usage

After [configuring a PostgreSQL-backed Holder](../INSTALLATION.md#local-and-postgres-standalone), use the registered `database` and the UUID of an existing account as `accountId`. This example reads from POSTGRES explicitly and updates through the Holder.

```java
final Holder<Account> accounts = database.getHolder(Account.class);
final Account persisted = accounts.findById(accountId, Tier.POSTGRES).orElseThrow();

accounts.update(persisted, entity -> entity.setDisplayName("Alice Chen"), () -> System.out.println("Account updated"), Throwable::printStackTrace);
```

The consumer receives the latest authoritative state as a working copy. The Engine sends the persistent delta and expected revision to this module. Use the success callback for actions that depend on the completed mutation.

## Benchmark results

Round-four ID reads used one four-connection pool. The direct bulk phases used two such pools and processed eight entities per batch. Each workload cell shows **successful calls/sec / P99 ms**.

| Workload | 1 worker | 10 workers | 100 workers | 1,000 workers |
| --- | ---: | ---: | ---: | ---: |
| PostgreSQL ID read | 1,367 / 1.3 | 3,780 / 14.2 | 5,878 / 55.5 | 6,538 / 272.7 |
| Batch insert | 150 / 21.5 | 830 / 31.8 | 985 / 362.6 | 980 / 1,000.0 |
| Batch delete | 195 / 20.1 | 990 / 28.0 | 974 / 391.5 | 988 / 1,004.0 |

The post-fix Windows Ultimate matrix measured 6,626.90 PostgreSQL ID reads/sec at 1,000 workers with P99 of 262.43 ms and zero errors. [Historical methodology and pool measurements](../TEST.md#benchmark-results) · [Post-fix campaign](../TEST.md#latest-verification).

The unified campaign checks PostgreSQL rows independently of Holder reads during revision protection, recovery, churn, and numerical persistence. The shutdown recheck also queries PostgreSQL directly to confirm that Engine-rejected Holder construction creates zero tables. [Unified verification](../TEST.md#unified-rounds-17-verification) · [Shutdown recheck](../TEST.md#u-01-shutdown-admission-recheck).

## Installation and build

Use `me.trae.foundation.database:Database-Postgres:1.0-SNAPSHOT`. It depends on Database-API, PostgreSQL JDBC 42.7.9, HikariCP 7.0.2, jOOQ 3.21.10, and Kryo 5.6.2. Database-API supplies Jackson Databind 3.2.1. Add Database-Engine for tier selection and Holder lifecycle integration.

**Verified results.** 9/9 module tests passed in the reported Windows post-fix Unified run. Round Five assessed the module at 10/10. Coverage includes type mapping, converter round-trips, batch rollback, optimistic revisions, advisory locks, tenant isolation, pool recovery, and resource cleanup.

The focused property storage run passed **4/4** sequential tests on PostgreSQL 17. [Focused verification](../TEST.md#focused-postgresql-property-storage).

Return to the [Database guide](../README.md), follow the [central installation guide](../INSTALLATION.md), or review [tests and benchmarks](../TEST.md).
