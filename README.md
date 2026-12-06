<h1 align="center">Foundation</h1>

<p align="center">A modular Java toolkit for database storage, Discord bots and webhooks, dependency injection, Minecraft platforms, Spring applications, and everyday utilities.</p>

<p align="center">
  <a href="https://openjdk.org/projects/jdk/25/"><img alt="Java 25" src="https://img.shields.io/badge/Java-25-ED8B00?logo=openjdk&logoColor=white"></a>
  <a href="https://maven.apache.org/"><img alt="Maven" src="https://img.shields.io/badge/Maven-Multi--module-C71A36?logo=apachemaven&logoColor=white"></a>
  <a href="https://discord.com/developers/docs/intro"><img alt="Discord" src="https://img.shields.io/badge/Discord-Bots%20%26%20Webhooks-5865F2?logo=discord&logoColor=white"></a>
  <a href="https://www.minecraft.net/"><img alt="Minecraft" src="https://img.shields.io/badge/Minecraft-Integrations-62B47A?logo=minecraft&logoColor=white"></a>
  <a href="https://spring.io/projects/spring-boot"><img alt="Spring Boot" src="https://img.shields.io/badge/Spring%20Boot-Modules-6DB33F?logo=springboot&logoColor=white"></a>
</p>

Foundation is organized as a Maven reactor. Each module can be used independently, so applications can choose the pieces that fit their stack.

## Contents

- [Modules](#modules)
  - [Database](#database)
  - [Discord](#discord)
  - [Injector](#injector)
  - [Minecraft](#minecraft)
  - [Spring](#spring)
  - [Utilities](#utilities)
- [Getting started](#getting-started)
- [Build](#build)
- [Testing](#testing)
- [Documentation](#documentation)

## Modules

| Module | What it provides |
| --- | --- |
| [Database](Database/README.md) | Typed entity storage across local memory, Redis, and PostgreSQL, with tenant isolation and distributed cache coherence |
| [Discord](Discord/README.md) | JDA bots with slash commands and event listeners, plus webhook messages and embeds |
| [Injector](Injector/README.md) | Constructor-based dependency injection and component lifecycle management |
| [Minecraft](Minecraft/README.md) | Shared Minecraft support and Paper/Velocity plugin frameworks |
| [Spring](Spring/README.md) | Reusable Spring Boot web features |
| [Utilities](Utilities/README.md) | General-purpose Java helpers and reusable search engines |

### Database

Use the same typed Holder API for entity reads, writes, and property lookups across LOCAL, Redis, and PostgreSQL. Holders define their storage tiers, tenant scope, and coherence policy. The Engine coordinates cache population, index ownership, and write ordering. See the [Database guide](Database/README.md).

| Maven module | Purpose |
| --- | --- |
| [Database-API](Database/Database-API/README.md) | Typed entity, Holder, property, converter, and storage contracts |
| [Database-Concurrency](Database/Database-Concurrency/README.md) | Per-key locks, request coalescing, and distributed lock contracts |
| [Database-Engine](Database/Database-Engine/README.md) | Holder registration, storage orchestration, cache coherence, and recovery |
| [Database-Local](Database/Database-Local/README.md) | Concurrent in-process storage with unique and group indexes |
| [Database-Postgres](Database/Database-Postgres/README.md) | Pooled PostgreSQL persistence, schema generation, and revision checks |
| [Database-Redis](Database/Database-Redis/README.md) | Redis storage, distributed leases, and Pub/Sub invalidation |

### Discord

Build bots with JDA and Injector, or send messages directly to a webhook URL. The bot framework manages startup, slash command registration, and event listeners. The webhook library sends text and embeds through Java's `HttpClient`, with synchronous and asynchronous dispatch and optional response and error callbacks. See the [Discord guide](Discord/README.md).

| Maven module | Purpose |
| --- | --- |
| [Discord-Bot-Framework](Discord/Discord-Bot-Framework/README.md) | Bot lifecycle, slash commands, subcommands, autocomplete, and event listeners |
| [Discord-Webhook](Discord/Discord-Webhook/README.md) | Message and embed objects, nested JSON serialization, and webhook HTTP dispatch |

The [full Webhook example](Discord/Discord-Webhook/README.md#full-example) builds every payload type and shows the complete JSON output.

### Injector

A lightweight dependency injector with constructor injection, application lifecycles, generic-aware providers, live component collections, and optional extensions. See the [Injector guide](Injector/README.md).

| Maven module | Purpose |
| --- | --- |
| [Injector-API](Injector/Injector-API/README.md) | Annotations, contracts, callbacks, extension SPI, and exceptions |
| [Injector-Commons-Extension](Injector/Injector-Extensions/Injector-Commons-Extension/README.md) | Annotation-based lifecycle hooks |
| [Injector-Configuration-Extension](Injector/Injector-Extensions/Injector-Configuration-Extension/README.md) | JSON/YAML configuration loading, saving, and reloading |
| [Injector-Core](Injector/Injector-Core/README.md) | Dependency resolution, component registration, and lifecycle runtime |
| [Injector-Extensions](Injector/Injector-Extensions/README.md) | Extension selection, application callbacks, and custom extension SPI |
| [Injector-Scheduler-Extension](Injector/Injector-Extensions/Injector-Scheduler-Extension/README.md) | Scheduled component methods and executor integration |

### Minecraft

Shared Minecraft support plus platform-specific plugin frameworks. Paper addons are optional and can be selected individually. See the [Minecraft guide](Minecraft/README.md).

Both frameworks include [search engines](Minecraft/README.md#search-engines) with exact and partial matching and colored feedback. Their guides cover the existing `search.types` implementations and creating custom Paper or Velocity searches.

| Maven module | Purpose |
| --- | --- |
| [Minecraft-Common](Minecraft/Minecraft-Common/README.md) | Shared code and Adventure text support |
| [Minecraft-Paper-Addons](Minecraft/Minecraft-Paper/Minecraft-Paper-Addons/README.md) | Optional Paper features: billboards, chat, damage, death, holograms, items, NPCs, recipes, sidebars, tab lists, teams, and windows |
| [Minecraft-Paper-Plugin-Framework](Minecraft/Minecraft-Paper/Minecraft-Paper-Plugin-Framework/README.md) | Paper plugin framework integrated with Utilities and Injector |
| [Minecraft-Velocity-Plugin-Framework](Minecraft/Minecraft-Velocity/Minecraft-Velocity-Plugin-Framework/README.md) | Velocity plugin framework integrated with Utilities and Injector |

### Spring

Reusable, auto-configured Spring Boot web components for servlet-based applications. Each module registers its beans through `@AutoConfiguration` when the JAR is on the classpath, with no manual wiring required. The modules share common request configuration and can otherwise be adopted independently. See the [Spring guide](Spring/README.md).

| Maven module | Purpose |
| --- | --- |
| [Spring-Common](Spring/Spring-Common/README.md) | Production flag, IP resolution, path canonicalization, and filter order constants |
| [Spring-Pages](Spring/Spring-Pages/README.md) | Page-as-a-class framework with role-based access, asset gating, cache control, navigation, and pagination |
| [Spring-Ratelimit](Spring/Spring-Ratelimit/README.md) | Annotation-driven rate limiting per IP or per account, with pluggable storage |
| [Spring-Security](Spring/Spring-Security/README.md) | Security response headers with per-directive CSP and double-submit CSRF protection |

### Utilities

A collection of Java helpers for reflection, strings, numbers, HTTP, files, hashing, Base64, Argon2, and functional interfaces, plus a reusable [search engine base](Utilities/README.md#search-engines). See the [Utilities guide](Utilities/README.md) for methods and examples.

## Getting started

Choose the module family that matches your application, install it from source, and add the corresponding Maven artifact. The examples use version `1.0-SNAPSHOT`; a local Maven installation makes those artifacts available to another project.

| Goal | Start with | Integration |
| --- | --- | --- |
| Store and retrieve typed entities | [Database installation guide](Database/INSTALLATION.md) | Add `Database-Engine` and the storage modules used by your Holders |
| Run a Discord bot with slash commands | [Bot framework quick start](Discord/Discord-Bot-Framework/README.md#quick-start) | Add `Discord-Bot-Framework` and extend `Bot` |
| Send Discord webhook messages | [Webhook quick start](Discord/Discord-Webhook/README.md#quick-start) | Add `Discord-Webhook`; Utilities is included transitively |
| Add configuration, scheduling, or lifecycle annotations | [Injector extensions](Injector/Injector-Extensions/README.md) | Add only the individual extensions used by the application |
| Wire components and control startup | [Injector quick start](Injector/README.md#quick-start) | Compile against `Injector-API`, with `Injector-Core` at runtime |
| Add web features to a Spring application | The Spring module guides above | Choose the required feature modules |
| Use general Java helpers | [Utilities](Utilities/README.md) | Add the Utilities artifact |

The root POM and several module-family POMs are aggregators. Depend on the library artifacts listed in their guides.

## Build

Use JDK 25 and Maven to build and install the complete project from the repository root:

```shell
mvn clean install
```

The root POM aggregates all module families and configures Java 25 compilation and JUnit tests.

To install selected modules from the repository root, use one of these commands.

```shell
mvn -f Database/pom.xml install
mvn -pl Discord/Discord-Bot-Framework,Discord/Discord-Webhook -am clean install
mvn -pl Injector/Injector-Extensions/Injector-Commons-Extension,Injector/Injector-Extensions/Injector-Configuration-Extension,Injector/Injector-Core,Injector/Injector-Extensions/Injector-Scheduler-Extension -am clean install
```

Java examples in the guides omit imports unless shown and may use Lombok. Foundation configures Lombok annotation processing in its parent POM; consumer projects using those example annotations need their own Lombok setup.

## Testing

| Suite | Command from the repository root | External services |
| --- | --- | --- |
| Injector and all extensions | `mvn -f Injector/pom.xml test` | None |
| Complete reactor | `mvn test` | Depends on the selected modules and integration tests |

## Documentation

Each family guide introduces its architecture and common usage; individual module guides explain configuration, API behavior, examples, and focused build commands.

- [Database](Database/README.md) covers the framework and its modules. The [installation guide](Database/INSTALLATION.md) covers storage setup, and the [verification report](Database/TEST.md) records tests and benchmarks.
- [Discord](Discord/README.md) covers module selection and installation. The [bot framework guide](Discord/Discord-Bot-Framework/README.md) covers setup, slash commands, and listeners. The [webhook guide](Discord/Discord-Webhook/README.md) covers messages, embeds, callbacks, and complete JSON examples.
- [Injector](Injector/README.md): application startup, constructor injection, providers, lifecycle, and optional extensions.
- [Minecraft](Minecraft/README.md): Paper and Velocity plugin frameworks, addon system, commands, and optional features.
- [Spring](Spring/README.md): [Common](Spring/Spring-Common/README.md), [Pages](Spring/Spring-Pages/README.md), [Ratelimit](Spring/Spring-Ratelimit/README.md), and [Security](Spring/Spring-Security/README.md).
- [Utilities](Utilities/README.md): helper APIs and usage examples.
