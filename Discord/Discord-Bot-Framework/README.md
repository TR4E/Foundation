<h1 align="center">Discord-Bot-Framework</h1>

<p align="center">A JDA bot framework with Injector-managed slash commands, event listeners, and lifecycle hooks.</p>

<p align="center">
  <a href="https://openjdk.org/projects/jdk/25/"><img alt="Java 25" src="https://img.shields.io/badge/Java-25-ED8B00?logo=openjdk&logoColor=white"></a>
  <a href="https://maven.apache.org/"><img alt="Maven" src="https://img.shields.io/badge/Maven-Library-C71A36?logo=apachemaven&logoColor=white"></a>
  <a href="https://docs.jda.wiki/"><img alt="JDA 6.7.0" src="https://img.shields.io/badge/JDA-6.7.0-5865F2?logo=discord&logoColor=white"></a>
</p>

## Contents

<details>
<summary>On this page</summary>

- [Installation](#installation)
- [Quick start](#quick-start)
- [Bot lifecycle](#bot-lifecycle)
- [Slash commands](#slash-commands)
- [Arguments and autocomplete](#arguments-and-autocomplete)
- [Listeners](#listeners)
- [Building](#building)

</details>

## Installation

Use JDK 25 and Maven. Install the framework and its reactor dependencies from the repository root.

```shell
mvn -pl Discord/Discord-Bot-Framework -am install
```

Add the framework to your application's Maven dependencies.

```xml
<!-- Discord Bot Framework -->
<dependency>
    <groupId>me.trae.foundation.discord</groupId>
    <artifactId>Discord-Bot-Framework</artifactId>
    <version>1.0-SNAPSHOT</version>
</dependency>
```

The framework includes JDA, Utilities, Injector-API, and the Commons, Scheduler, and Configuration extensions. Injector-Core is included at runtime. If you package a combined JAR, merge the Injector service descriptors so its runtime and extensions can be discovered. See the [Injector extension guide](../../Injector/Injector-Extensions/README.md#installation).

## Quick start

Create a bot application in the Discord Developer Portal and install it in a test server with the `bot` and `applications.commands` scopes. Leave the Interactions Endpoint URL unset so JDA receives interactions through the Gateway. Set `DISCORD_BOT_TOKEN` in the environment used to launch the application. See the [JDA interaction requirements](https://docs.jda.wiki/net/dv8tion/jda/api/events/interaction/command/CommandAutoCompleteInteractionEvent.html).

Create `ExampleBot.java` in the `example.bot` package. Annotate the concrete bot class with Injector's `@Application` and supply the token and gateway intents. This example uses an empty intent collection for its slash command.

```java
package example.bot;

import me.trae.foundation.discord.bot.framework.Bot;
import me.trae.foundation.injector.api.annotation.Application;
import net.dv8tion.jda.api.requests.GatewayIntent;

import java.util.Collection;
import java.util.Collections;

@Application
public final class ExampleBot extends Bot {

    public static void main(final String[] args) {
        new ExampleBot().initialize();
    }

    @Override
    protected String getToken() {
        return System.getenv("DISCORD_BOT_TOKEN");
    }

    @Override
    protected Collection<GatewayIntent> getIntents() {
        return Collections.emptyList();
    }
}
```

Create `PingCommand.java` in the same package. Injector scans the application's package and its subpackages for components. Annotate each command with `@Singleton` so the framework can register it.

```java
package example.bot;

import me.trae.foundation.discord.bot.framework.command.Command;
import me.trae.foundation.injector.api.annotation.Singleton;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;

import java.util.Collections;

@Singleton
public final class PingCommand extends Command<ExampleBot> {

    public PingCommand() {
        super("ping", "Check whether the bot is responding", Collections.emptySet());
    }

    @Override
    public void execute(final SlashCommandInteractionEvent event) {
        event.reply("Pong!").queue();
    }
}
```

Run `ExampleBot.main()`. After the command is published, run `/ping` in the test server to receive `Pong!`.

## Bot lifecycle

[`Bot`](src/main/java/me/trae/foundation/discord/bot/framework/Bot.java) creates a lightweight JDA client through `JDABuilder.createLight`. During `initialize()`, it starts Injector, registers commands and listeners, waits for JDA readiness, builds the command tree, and queues command publication. It then registers a JVM shutdown hook and fires the initialize event. Discord's responses to the publication requests are logged asynchronously.

The JVM hook calls `shutdown()` to dispatch the shutdown event, stop Injector, close JDA, and shut down the framework executors. Call `shutdown()` directly to stop the bot while keeping the JVM running. Use `getJda()` to access the underlying client. Injector scheduling uses the bot's single-threaded synchronous executor and its virtual-thread asynchronous executor. The Configuration extension uses the working directory by default. Override `getDataFolder()` to choose another location.

## Slash commands

Extend [`Command<Parent>`](src/main/java/me/trae/foundation/discord/bot/framework/command/Command.java) and implement `execute(event)`. Use the concrete bot type as the parent of a root command and a command class as the parent of a subcommand. For example, `StatusCommand extends Command<AdminCommand>` becomes `/admin status` when `AdminCommand` is a root command. A command with children under that root becomes a subcommand group, such as `/admin server status`.

The tree supports three levels and requires unique labels among siblings. Declare arguments on commands that have no children. Registration and routing use the command label. Pass `Collections.emptySet()` for the constructor's aliases parameter.

| Override | Default | Effect |
| --- | --- | --- |
| `isGuildOnly()` | `true` | Restricts the root command's interaction context to guilds |
| `getAllowedGuildIds()` | `null` | Publishes a root command globally by default, or publishes it to the listed guilds when a set is supplied. Also checks the guild against the command selected for execution |
| `getDefaultPermissions()` | `DefaultMemberPermissions.ENABLED` | Sets the Discord-side default member permissions on the root command |
| `getRequiredPermissions()` | `null` | Checks permissions on the command selected for execution. A supplied set requires the member to have at least one of its permissions |

Startup queues replacement of the application's global command list and the command list in each targeted guild available to JDA. Guild allowlists and runtime member permissions are checked on the resolved command. Define runtime restrictions on each subcommand that needs them.

The framework runs `execute(event)` on a virtual thread. Use JDA's `event.reply(...).queue()` or `event.deferReply().queue()` to acknowledge the interaction.

## Arguments and autocomplete

Override `getArguments()` to return [`Argument`](src/main/java/me/trae/foundation/discord/bot/framework/command/argument/Argument.java) definitions. Factories support strings, integers, numbers, booleans, users, channels, roles, mentionables, and attachments. Choose `ArgumentState.REQUIRED` or `ArgumentState.OPTIONAL`. The framework publishes required options first. Read their values in `execute(event)` through JDA's `event.getOption(...)`.

For autocomplete on `string(...)`, `integer(...)`, or `number(...)` options, supply a `Supplier<List<String>>` or a `Function<AutoCompleteQuery, List<String>>` when building the argument. Add these imports in the command class.

```java
import me.trae.foundation.discord.bot.framework.command.argument.Argument;
import me.trae.foundation.discord.bot.framework.command.argument.ArgumentState;

import java.util.Collection;
import java.util.List;
```

For example, a release command could suggest environments.

```java
@Override
public Collection<Argument> getArguments() {
    return List.of(Argument.string("environment", "Environment to inspect", ArgumentState.REQUIRED, () -> List.of("development", "staging", "production")));
}
```

The framework filters suggestions by a case-insensitive prefix and takes up to 25 matches. It sends choices matching the option type and drops suggestions that fail to parse as a long for `integer(...)` or a double for `number(...)`. It also drops non-finite values and numbers outside Discord's allowed range individually, leaving valid suggestions in the reply. Autocomplete runs independently of command execution. Use it for values that are safe to suggest without the execution permission checks. See the [JDA autocomplete query contract](https://docs.jda.wiki/net/dv8tion/jda/api/interactions/AutoCompleteQuery.html).

## Listeners

Implement the framework's [`Listener`](src/main/java/me/trae/foundation/discord/bot/framework/event/Listener.java) marker interface in a `@Singleton` component and annotate handler methods with JDA's `@SubscribeEvent`. The bot registers the component with JDA when Injector registers it and removes it when Injector unregisters it.

| Event | When it fires |
| --- | --- |
| [`BotInitializeEvent`](src/main/java/me/trae/foundation/discord/bot/framework/bot/events/BotInitializeEvent.java) | After JDA is ready and the bot queues slash command publication |
| [`BotShutdownEvent`](src/main/java/me/trae/foundation/discord/bot/framework/bot/events/BotShutdownEvent.java) | Before Injector and JDA shut down |
| [`ConfigSaveEvent`](src/main/java/me/trae/foundation/discord/bot/framework/config/events/ConfigSaveEvent.java) | When the Configuration extension reports a save |
| [`ConfigReloadEvent`](src/main/java/me/trae/foundation/discord/bot/framework/config/events/ConfigReloadEvent.java) | When the Configuration extension reports a reload |

All four events expose `getBot()`. The configuration events also expose `getConfigurationClass()`.

## Building

Compile the bot framework and its reactor dependencies from the repository root.

```shell
mvn -pl Discord/Discord-Bot-Framework -am compile
```

Return to the [Discord README](../README.md) or the [Foundation README](../../README.md).
