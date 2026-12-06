package me.trae.foundation.discord.bot.framework.command;

import lombok.AllArgsConstructor;
import lombok.CustomLog;
import me.trae.foundation.discord.bot.framework.command.argument.Argument;
import me.trae.foundation.discord.bot.framework.event.Listener;
import net.dv8tion.jda.api.events.interaction.command.CommandAutoCompleteInteractionEvent;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.hooks.SubscribeEvent;
import net.dv8tion.jda.api.interactions.AutoCompleteQuery;

import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executor;

@CustomLog
@AllArgsConstructor
public final class CommandListener implements Listener {

    private static final String UNKNOWN_COMMAND_USAGE = "Unknown command.";
    private static final String UNAVAILABLE_COMMAND_USAGE = "This command is not available here.";
    private static final String NO_PERMISSION_COMMAND_USAGE = "You do not have permission to use this command.";

    private static final int MAXIMUM_CHOICES = 25;

    private final CommandService commandService;
    private final Executor executor;

    @SubscribeEvent
    public void onSlashCommandInteraction(final SlashCommandInteractionEvent event) {
        final Command<?> command = this.commandService.resolveCommand(event.getName(), event.getSubcommandGroup(), event.getSubcommandName());
        if (command == null) {
            event.reply(UNKNOWN_COMMAND_USAGE).setEphemeral(true).queue();
            return;
        }

        if (!command.isAllowedGuild(event.getGuild())) {
            event.reply(UNAVAILABLE_COMMAND_USAGE).setEphemeral(true).queue();
            return;
        }

        if (!command.hasRequiredPermissions(event.getMember())) {
            event.reply(NO_PERMISSION_COMMAND_USAGE).setEphemeral(true).queue();
            return;
        }

        this.executor.execute(() -> this.execute(command, event));
    }

    @SubscribeEvent
    public void onCommandAutoCompleteInteraction(final CommandAutoCompleteInteractionEvent event) {
        final Command<?> command = this.commandService.resolveCommand(event.getName(), event.getSubcommandGroup(), event.getSubcommandName());
        if (command == null) {
            event.replyChoices(Collections.emptyList()).queue();
            return;
        }

        final AutoCompleteQuery query = event.getFocusedOption();

        final Argument argument = command.getArgument(query.getName()).orElse(null);

        if (argument == null || argument.getAutoComplete() == null) {
            event.replyChoices(Collections.emptyList()).queue();
            return;
        }

        this.executor.execute(() -> this.autoComplete(event, query, argument));
    }

    private void execute(final Command<?> command, final SlashCommandInteractionEvent event) {
        try {
            command.execute(event);
        } catch (final Exception exception) {
            LOGGER.error("Failed to execute {}", event.getFullCommandName(), exception);
        }
    }

    private void autoComplete(final CommandAutoCompleteInteractionEvent event, final AutoCompleteQuery query, final Argument argument) {
        try {
            final List<String> values = argument.getAutoComplete().apply(query).stream().filter(value -> value.toLowerCase(Locale.ROOT).startsWith(query.getValue().toLowerCase(Locale.ROOT))).limit(MAXIMUM_CHOICES).toList();

            event.replyChoices(argument.toChoices(values)).queue();
        } catch (final Exception exception) {
            LOGGER.error("Failed to auto complete {}", event.getFullCommandName(), exception);

            event.replyChoices(Collections.emptyList()).queue();
        }
    }
}