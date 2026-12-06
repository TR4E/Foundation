package me.trae.foundation.discord.bot.framework.command;

import me.trae.foundation.discord.bot.framework.command.argument.Argument;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;

import java.util.Collection;
import java.util.Collections;

abstract class TestCommand<Parent> extends Command<Parent> {

    private final Collection<Argument> arguments;

    TestCommand(final String label, final Collection<Argument> arguments) {
        super(label, "Test command", Collections.emptySet());

        this.arguments = arguments;
    }

    TestCommand(final String label) {
        this(label, Collections.emptyList());
    }

    @Override
    public final Collection<Argument> getArguments() {
        return this.arguments;
    }

    @Override
    public final void execute(final SlashCommandInteractionEvent event) {
        throw new UnsupportedOperationException();
    }
}