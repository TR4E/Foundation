package me.trae.foundation.discord.bot.framework;

import lombok.AccessLevel;
import lombok.CustomLog;
import lombok.Getter;
import me.trae.foundation.discord.bot.framework.bot.events.BotInitializeEvent;
import me.trae.foundation.discord.bot.framework.bot.events.BotShutdownEvent;
import me.trae.foundation.discord.bot.framework.command.Command;
import me.trae.foundation.discord.bot.framework.command.CommandListener;
import me.trae.foundation.discord.bot.framework.command.CommandPublisher;
import me.trae.foundation.discord.bot.framework.command.CommandService;
import me.trae.foundation.discord.bot.framework.config.events.ConfigReloadEvent;
import me.trae.foundation.discord.bot.framework.config.events.ConfigSaveEvent;
import me.trae.foundation.discord.bot.framework.event.Listener;
import me.trae.foundation.injector.api.Injector;
import me.trae.foundation.injector.api.callback.ApplicationCallback;
import me.trae.foundation.injector.extensions.configuration.callback.ConfigurationCallback;
import me.trae.foundation.injector.extensions.scheduler.callback.SchedulerCallback;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.hooks.AnnotatedEventManager;
import net.dv8tion.jda.api.requests.GatewayIntent;

import java.time.Duration;
import java.util.Collection;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@CustomLog
@Getter
public abstract class Bot implements ApplicationCallback, SchedulerCallback, ConfigurationCallback {

    private static final Duration SHUTDOWN_TIMEOUT = Duration.ofSeconds(10L);

    private final ExecutorService synchronousExecutor = Executors.newSingleThreadExecutor(Thread.ofPlatform().name("Bot-Synchronous").factory());
    private final ExecutorService asynchronousExecutor = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("Bot-Asynchronous-", 0).factory());

    private final CommandService commandService = new CommandService();
    private final CommandPublisher commandPublisher = new CommandPublisher();
    private final CommandListener commandListener = new CommandListener(this.commandService, this.asynchronousExecutor);

    @Getter(AccessLevel.NONE)
    private final Thread shutdownHook = new Thread(this::shutdown, "Bot-Shutdown");

    private JDA jda;
    private volatile boolean initialized;

    public final void initialize() {
        if (this.jda != null) {
            throw new IllegalStateException("Bot already initialized");
        }

        try {
            this.jda = JDABuilder.createLight(this.getToken(), this.getIntents())
                    .setEventManager(new AnnotatedEventManager())
                    .setEnableShutdownHook(false)
                    .build();

            this.jda.addEventListener(this.commandListener);

            Injector.INSTANCE.initialize(this);

            this.initialized = true;

            this.jda.awaitReady();

            this.commandService.build();

            this.commandPublisher.publish(this.jda, this.commandService.getRootCommandMap().values());

            synchronized (this) {
                if (this.initialized) {
                    Runtime.getRuntime().addShutdownHook(this.shutdownHook);
                }
            }
        } catch (final InterruptedException exception) {
            Thread.currentThread().interrupt();

            this.onInitializeFailure(exception);

            return;
        } catch (final Exception exception) {
            this.onInitializeFailure(exception);
            return;
        }

        this.jda.getEventManager().handle(new BotInitializeEvent(this.jda, this));
    }

    public final void shutdown() {
        synchronized (this) {
            if (!this.initialized) {
                return;
            }

            this.initialized = false;
        }

        this.jda.getEventManager().handle(new BotShutdownEvent(this.jda, this));

        Injector.INSTANCE.shutdown(this);

        this.jda.shutdown();

        try {
            if (!this.jda.awaitShutdown(SHUTDOWN_TIMEOUT)) {
                this.jda.shutdownNow();

                this.jda.awaitShutdown();
            }
        } catch (final InterruptedException exception) {
            Thread.currentThread().interrupt();
        }

        this.synchronousExecutor.shutdown();
        this.asynchronousExecutor.shutdown();

        if (Thread.currentThread() != this.shutdownHook) {
            try {
                Runtime.getRuntime().removeShutdownHook(this.shutdownHook);
            } catch (final IllegalStateException exception) {
                LOGGER.debug("JVM shutdown is already in progress");
            }
        }
    }

    @Override
    public final void onComponentRegister(final Object component) {
        if (this.jda == null) {
            throw new IllegalStateException("Cannot register %s before the bot is initialized".formatted(component.getClass().getName()));
        }

        if (component instanceof final Listener listener) {
            this.jda.addEventListener(listener);
        }

        if (component instanceof final Command<?> command) {
            this.commandService.register(command);
        }
    }

    @Override
    public final void onComponentUnregister(final Object component) {
        if (this.jda == null) {
            throw new IllegalStateException("Cannot unregister %s before the bot is initialized".formatted(component.getClass().getName()));
        }

        if (component instanceof final Listener listener) {
            this.jda.removeEventListener(listener);
        }

        if (component instanceof final Command<?> command) {
            this.commandService.unregister(command);
        }
    }

    @Override
    public final void onApplicationFailure(final Throwable throwable) {
        LOGGER.error("Failed to start {}", this.getClass().getSimpleName(), throwable);
    }

    @Override
    public final void onConfigurationSave(final Class<?> type) {
        if (this.jda == null) {
            return;
        }

        this.jda.getEventManager().handle(new ConfigSaveEvent(this.jda, this, type));
    }

    @Override
    public final void onConfigurationReload(final Class<?> type) {
        if (this.jda == null) {
            return;
        }

        this.jda.getEventManager().handle(new ConfigReloadEvent(this.jda, this, type));
    }

    protected abstract String getToken();

    protected abstract Collection<GatewayIntent> getIntents();

    private void onInitializeFailure(final Exception exception) {
        if (this.initialized) {
            this.initialized = false;

            Injector.INSTANCE.shutdown(this);
        }

        if (this.jda != null) {
            this.jda.shutdownNow();

            this.jda = null;
        }

        this.onApplicationFailure(exception);

        this.synchronousExecutor.shutdown();
        this.asynchronousExecutor.shutdown();
    }
}