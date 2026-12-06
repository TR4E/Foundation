package me.trae.foundation.discord.bot.framework.command.argument;

import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Getter;
import net.dv8tion.jda.api.interactions.AutoCompleteQuery;
import net.dv8tion.jda.api.interactions.commands.Command;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.build.OptionData;

import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;

@AllArgsConstructor(access = AccessLevel.PRIVATE)
@Getter
public final class Argument {

    private final OptionType optionType;
    private final String name, description;
    private final ArgumentState state;
    private final Function<AutoCompleteQuery, List<String>> autoComplete;

    public static Argument string(final String name, final String description, final ArgumentState state, final Function<AutoCompleteQuery, List<String>> autoComplete) {
        return new Argument(OptionType.STRING, name, description, state, autoComplete);
    }

    public static Argument string(final String name, final String description, final ArgumentState state, final Supplier<List<String>> autoComplete) {
        return string(name, description, state, _ -> autoComplete.get());
    }

    public static Argument string(final String name, final String description, final ArgumentState state) {
        return new Argument(OptionType.STRING, name, description, state, null);
    }

    public static Argument integer(final String name, final String description, final ArgumentState state, final Function<AutoCompleteQuery, List<String>> autoComplete) {
        return new Argument(OptionType.INTEGER, name, description, state, autoComplete);
    }

    public static Argument integer(final String name, final String description, final ArgumentState state, final Supplier<List<String>> autoComplete) {
        return integer(name, description, state, _ -> autoComplete.get());
    }

    public static Argument integer(final String name, final String description, final ArgumentState state) {
        return new Argument(OptionType.INTEGER, name, description, state, null);
    }

    public static Argument number(final String name, final String description, final ArgumentState state, final Function<AutoCompleteQuery, List<String>> autoComplete) {
        return new Argument(OptionType.NUMBER, name, description, state, autoComplete);
    }

    public static Argument number(final String name, final String description, final ArgumentState state, final Supplier<List<String>> autoComplete) {
        return number(name, description, state, _ -> autoComplete.get());
    }

    public static Argument number(final String name, final String description, final ArgumentState state) {
        return new Argument(OptionType.NUMBER, name, description, state, null);
    }

    public static Argument bool(final String name, final String description, final ArgumentState state) {
        return new Argument(OptionType.BOOLEAN, name, description, state, null);
    }

    public static Argument user(final String name, final String description, final ArgumentState state) {
        return new Argument(OptionType.USER, name, description, state, null);
    }

    public static Argument channel(final String name, final String description, final ArgumentState state) {
        return new Argument(OptionType.CHANNEL, name, description, state, null);
    }

    public static Argument role(final String name, final String description, final ArgumentState state) {
        return new Argument(OptionType.ROLE, name, description, state, null);
    }

    public static Argument mentionable(final String name, final String description, final ArgumentState state) {
        return new Argument(OptionType.MENTIONABLE, name, description, state, null);
    }

    public static Argument attachment(final String name, final String description, final ArgumentState state) {
        return new Argument(OptionType.ATTACHMENT, name, description, state, null);
    }

    public OptionData toData() {
        return new OptionData(this.optionType, this.name, this.description, this.state == ArgumentState.REQUIRED, this.autoComplete != null);
    }

    public List<Command.Choice> toChoices(final List<String> values) {
        return ArgumentChoices.toChoices(this.optionType, values);
    }
}