<h1 align="center">Discord</h1>

<p align="center">Discord bots and webhook messages for Java applications.</p>

<p align="center">
  <a href="https://openjdk.org/projects/jdk/25/"><img alt="Java 25" src="https://img.shields.io/badge/Java-25-ED8B00?logo=openjdk&logoColor=white"></a>
  <a href="https://maven.apache.org/"><img alt="Maven" src="https://img.shields.io/badge/Maven-Multi--module-C71A36?logo=apachemaven&logoColor=white"></a>
  <a href="https://discord.com/developers/docs/intro"><img alt="Discord" src="https://img.shields.io/badge/Discord-Bots%20%26%20Webhooks-5865F2?logo=discord&logoColor=white"></a>
</p>

Use Discord-Bot-Framework to handle slash commands and Discord events in a JDA bot. Use Discord-Webhook to post text or embeds to a webhook URL, such as deployment notifications or service updates.

## Contents

<details>
<summary>On this page</summary>

- [Modules](#modules)
- [Installation](#installation)
- [Building](#building)

</details>

## Modules

| Module | Artifact | Purpose |
| --- | --- | --- |
| [Discord-Bot-Framework](Discord-Bot-Framework/README.md) | `me.trae.foundation.discord:Discord-Bot-Framework` | Start and stop a JDA bot, discover commands and listeners with Injector, and publish global or guild-specific slash commands |
| [Discord-Webhook](Discord-Webhook/README.md) | `me.trae.foundation.discord:Discord-Webhook` | Compose webhook messages and embeds, serialize their payloads, and dispatch HTTP requests with optional response and error callbacks |

`Discord` is a Maven parent and aggregator with `pom` packaging. Add the individual library artifacts your application uses.

## Installation

Use JDK 25 and Maven. Install both libraries and their reactor dependencies from the repository root.

```shell
mvn -pl Discord/Discord-Bot-Framework,Discord/Discord-Webhook -am install
```

Add the dependency for the library you want to use. Include both entries if your application needs a bot and webhook dispatch.

```xml
<dependencies>
    <!-- Discord Bot Framework -->
    <dependency>
        <groupId>me.trae.foundation.discord</groupId>
        <artifactId>Discord-Bot-Framework</artifactId>
        <version>1.0-SNAPSHOT</version>
    </dependency>

    <!-- Discord Webhook -->
    <dependency>
        <groupId>me.trae.foundation.discord</groupId>
        <artifactId>Discord-Webhook</artifactId>
        <version>1.0-SNAPSHOT</version>
    </dependency>
</dependencies>
```

Both artifacts include [Utilities](../Utilities/README.md). The bot framework also brings in JDA and [Injector](../Injector/README.md). Follow the [bot quick start](Discord-Bot-Framework/README.md#quick-start) to register `/ping` or the [webhook quick start](Discord-Webhook/README.md#quick-start) to send your first message.

## Building

Compile both libraries from the repository root. To compile a single library, pass its module path to `-pl`.

```shell
mvn -pl Discord/Discord-Bot-Framework,Discord/Discord-Webhook -am compile
```

Return to the [Foundation README](../README.md).
