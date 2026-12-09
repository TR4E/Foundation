<h1 align="center">Database-API</h1>

<p align="center">Typed contracts for entities, Holders, properties, storage providers, and drivers.</p>

<p align="center">
  <a href="https://openjdk.org/projects/jdk/25/"><img alt="Java 25" src="https://img.shields.io/badge/Java-25-ED8B00?logo=openjdk&logoColor=white"></a>
  <a href="https://maven.apache.org/"><img alt="Maven" src="https://img.shields.io/badge/Maven-Library-C71A36?logo=apachemaven&logoColor=white"></a>
</p>

Database-API defines the vocabulary shared by application code, the Engine, and storage implementations. Every Holder binds an entity type, and each property independently binds the type used to read, write, and query its value.

## Contents

<details>
<summary>On this page</summary>

- [At a glance](#at-a-glance)
- [Entities and properties](#entities-and-properties)
- [Conditions and queries](#conditions-and-queries)
- [Storage contracts](#storage-contracts)
- [Tiers and scopes](#tiers-and-scopes)
- [Usage](#usage)
- [Installation and build](#installation-and-build)

</details>

## At a glance

| Contract | Purpose |
| --- | --- |
| [`Database`](src/main/java/me/trae/foundation/database/api/Database.java) | Expose tenant identity, available providers, and typed Holder registration and lookup. |
| [`Entity`](src/main/java/me/trae/foundation/database/api/entity/Entity.java) | Expose the stable UUID owned by the implementing class through `getId()`. |
| [`Holder<E>`](src/main/java/me/trae/foundation/database/api/holder/Holder.java) | Save, update, delete, and query entities through a namespace, table, tier policy, and scope. |
| [`Property<E, Value>`](src/main/java/me/trae/foundation/database/api/property/Property.java) | Declare typed accessors, tags, collection component types, and optional SQL index and converter metadata. |
| [`ValueConverter<Value, Stored>`](src/main/java/me/trae/foundation/database/api/converter/ValueConverter.java) | Declare both Java types and translate between the application value and its stored representation. |
| [`Driver`](src/main/java/me/trae/foundation/database/api/driver/Driver.java) | Open and close backend resources through an `AutoCloseable` contract. |

## Entities and properties

An entity implements `Entity` by exposing its own UUID through `getId()`. It also supplies the one-argument UUID constructor used by the Engine and backend codecs. See the [Account example](../INSTALLATION.md#entity) for UUID-only equality. `Property.create` takes a typed getter and setter. Its overloads support tags alone, an index type, a converter, or both an index type and a converter. `getStoredType()` reports the converter's stored type when present.

| Factory | Property value | Component metadata |
| --- | --- | --- |
| `Property.createList` | `List<Element>` | `getElementType()` |
| `Property.createSet` | `Set<Element>` | `getElementType()` |
| `Property.createMap` | `Map<Key, Value>` | `getKeyType()` and `getMapValueType()` |

Pass the component classes explicitly, using boxed classes for primitive values. The typed factories take a property name, getter, setter, and tags, with SQL index and converter options available through the existing `Property.create` overloads. See the [factory declarations](../INSTALLATION.md#collection-property-factories) and [PostgreSQL mappings](../Database-Postgres/README.md#property-mapping).

| Property setting | Meaning |
| --- | --- |
| `INDEX_UNIQUE` | Reserve a single owner for a non-null cache index key. |
| `INDEX_GROUP` | Associate a cache index key with multiple entity IDs. |
| `MEMORY` | Exclude the property from PostgreSQL and allow LOCAL and Redis to carry it under their normal cache policies. |
| `IndexType` | Request a PostgreSQL `BTREE`, `HASH`, `GIN`, `GIST`, `BRIN`, or `UNIQUE` index. |

Use one cache index tag per property. Properties expose typed accessors for the framework. Application code uses entity getters and setters, and passes the registered property to lookup methods. The [Coordinate example](../INSTALLATION.md#valueconverter) attaches a converter for a custom type. The framework converts values internally for storage, copying, change detection, and indexed comparisons. A native `UUID` property needs only its regular accessors.

## Conditions and queries

| Condition family | Factories |
| --- | --- |
| Equality and nulls | `equalTo`, `notEqualTo`, `isNull`, `isNotNull` |
| Scalar comparison | `greaterThan`, `greaterThanOrEqualTo`, `lessThan`, `lessThanOrEqualTo`, inclusive `between`, `in`, `notIn` |
| Literal strings | `contains`, `startsWith`, `endsWith`. Matching is case-sensitive and treats `%` and `_` literally. |
| Lists and sets | `containsElement`, `containsAll`, `containsAny`, `isEmpty`, `isNotEmpty`, and exact equality. Lists retain order and duplicates. Sets compare membership. |
| Maps | `containsKey`, `containsValue`, `containsEntry`, `isEmpty`, `isNotEmpty`, and exact equality of key-value associations. Each entry must match a distinct counterpart, including when decimal keys compare equal across scales. |
| JSON paths | `Condition.field(FieldType.class, condition, path...)` compares a field in a structured value using its serialized JSON representation. |

Ordinary conditions skip null property values. Equality and range operands and individual `IN` operands must be non-null. Collection members and map keys and values can be null. Empty `in` and `containsAny` match nothing. Empty `notIn` matches all non-null eligible values, and empty `containsAll` matches every non-null eligible collection. Range comparisons and sorting require supported unconverted types.

LOCAL, Redis, and PostgreSQL share the Jackson mapping in Database-API. Use serialized field names and scalar operand types that match the emitted JSON. This includes Jackson annotations and custom serializers. Array positions are zero-based. Negative positions count from the end. Typed maps use arrays of `[key, value]` pairs, so a path of `"0", "1"` selects the first entry's value. An explicit JSON null matches `isNull()`. Missing fields and null root properties match neither `isNull()` nor `isNotNull()` at a path. Converter-backed paths address the converted representation. PostgreSQL requires a JSONB column. [PostgreSQL query example](../Database-Postgres/README.md#queries).

`Query.create(Entity.class)` returns an immutable query for the supplied entity type. `where` combines conditions with AND, `orWhere` adds OR, and either method accepts a filter-only query of the same entity type as a parenthesized group. AND binds before OR. `sort` applies directions in declaration order with nulls last in both directions. Entity ID breaks ties. `limit(int)` accepts positive integers, and `getLimit()` returns zero for an unbounded query. The separate `Limit` type was removed. `findByQuery` applies a one-result limit without changing the supplied query.

Condition operands are snapshotted. Custom object operands must be records with copyable components or safely copyable through Java serialization. The Holder validates descriptor registration and tier compatibility before execution. [Holder examples and tier capabilities](../INSTALLATION.md#queries).

`contains(String)` searches strings. Generic conditions keep scalar, collection element, and map operand types tied to the property at compile time. Collection and map conditions also check declared component metadata. Use `findByCondition` and `findAllByCondition` for conditions and `findByProperty` and `findAllByProperty` for exact-value lookups, including supported null values.

## Storage contracts

| Contract | Operations |
| --- | --- |
| `Storage<Key, Value>` | Save, delete, and retrieve entries inline or in bulk. Exposes `contains`, `size`, and provider-dependent conditional writes and deletes. |
| `IndexStorage` | Add and remove entity IDs under a group key, and retrieve its current members. |
| `PersistentStorage<E>` | Read entity and revision snapshots, find by property or typed query, update or delete against an expected revision, and execute work under a backend-specific lock. |
| `StorageProvider` | Declare a tier and create stores by namespace and tenant scope. Entity metadata flows through `createEntityStorage`. |
| `DistributedStorageProvider` | Run work by namespace and entity ID, verify the current lease, and open a targeted coherence channel with update, deletion, and bulk listeners. |
| [`CoherenceChannel`](src/main/java/me/trae/foundation/database/api/coherence/CoherenceChannel.java) | Retain and release entity interests, bracket bulk reads, prune unused interests, publish mutations, and close the channel. |

The default conditional methods and `createIndex` throw `UnsupportedOperationException`. Check the provider's contract before using those operations directly.

Providers implementing `PersistentStorage.findAllByQuery` return freshly materialized entities with independently owned persistent values. LOCAL and Redis implement `Storage.stream()` for tier-local iteration. Redis also implements non-refreshing batched reads for indexed candidates subject to expiration.

## Tiers and scopes

| Contract | Values | Role |
| --- | --- | --- |
| `Tier` | `LOCAL`, `REDIS`, `POSTGRES` | Select in-process, remote Redis, and persistent PostgreSQL storage. |
| `TenantScope` | `SHARED`, `ISOLATED` | Select shared backend data or tenant-partitioned Redis keys and PostgreSQL rows. |
| `CoherenceScope` | `STANDALONE`, `DISTRIBUTED` | Select standalone cache behavior or Redis-based cross-instance coherence. |

## Numerical mutations

`Holder` exposes `increment` and `decrement` with synchronous completion callbacks and `incrementBuffered` and `decrementBuffered` for local accumulation. Use the registered property instance and matching `Integer`, `Long`, `Float`, or `Double` amount. An unregistered immediate descriptor invokes the failure callback. A closed registry rejects buffered submissions synchronously. An accepted buffered call can still fail during a later flush. The Engine owns scheduling and the concrete Holder exposes inspection and manual resolution. [Installation guide](../INSTALLATION.md#numerical-mutations) · [Round Seven fix verification](../TEST.md#round-seven-fix-verification).

The `Database.requireOpen()` contract gives construction and registration a shared admission check. The Engine calls it before Holder initialization can allocate resources. The shutdown recheck verified the contract against both construction and shutdown orderings. [Unified lifecycle recheck](../TEST.md#u-01-shutdown-admission-recheck).

## Usage

Given a `Database` with `AccountHolder` registered, query a typed property directly. The [installation guide](../INSTALLATION.md#holder-registration) supplies the sample definitions and registration.

```java
final Holder<Account> accounts = database.getHolder(Account.class);
final Optional<Account> account = accounts.findByProperty(AccountProperties.EMAIL, "alice@example.com");
```

`findById()` takes a UUID. `findByProperty()` returns one match, and `findAllByProperty()` returns a set. Each lookup accepts one tier, a set of tiers, or the Holder's assigned tiers through convenience overloads. With `EntityHolder`, reads return isolated copies. Use ordinary setters before `save()` when creating an entity, and put changes to existing entities inside the typed consumer passed to `update()`. `delete()` removes the entity by ID. All three mutations take success and failure callbacks.

`Holder<E>` also exposes `pin()`, `unpin()`, and pinned-state checks. The Engine applies them to eligible `MANUAL` and `HYBRID` LOCAL caches and rejects retired snapshots when they would repopulate a missing entry. [Holder operation guidance](../INSTALLATION.md#entity-operations).

## Installation and build

Use `me.trae.foundation.database:Database-API:1.0-SNAPSHOT` for a contracts-only dependency. API has no backend or Concurrency dependency. Engine and all three storage providers depend on it.

**Verified results.** 4/4 module tests passed in the reported Windows post-fix Unified run. Round Five assessed the module at 10/10. The suite covers property tags and accessors, converter stored types, default entity-provider delegation, and unsupported conditional defaults. [Latest verification](../TEST.md#latest-verification) · [Historical module assessment](../TEST.md#module-scores).

Return to the [Database guide](../README.md), follow the [central installation guide](../INSTALLATION.md), or review [tests and benchmarks](../TEST.md).
