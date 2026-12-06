package me.trae.foundation.discord.bot.framework.command.argument;

import net.dv8tion.jda.api.interactions.commands.Command;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.build.OptionData;

import java.util.List;
import java.util.Objects;

public final class ArgumentChoices {

    public static List<Command.Choice> toChoices(final OptionType optionType, final List<String> values) {
        if (optionType == OptionType.INTEGER) {
            return values.stream().map(ArgumentChoices::toLongChoice).filter(Objects::nonNull).toList();
        }

        if (optionType == OptionType.NUMBER) {
            return values.stream().map(ArgumentChoices::toDoubleChoice).filter(Objects::nonNull).toList();
        }

        return values.stream().map(ArgumentChoices::toStringChoice).filter(Objects::nonNull).toList();
    }

    private static Command.Choice toStringChoice(final String value) {
        try {
            return new Command.Choice(value, value);
        } catch (final IllegalArgumentException exception) {
            return null;
        }
    }

    private static Command.Choice toLongChoice(final String value) {
        try {
            final long number = Long.parseLong(value);

            if (isOutOfRange(number)) {
                return null;
            }

            return new Command.Choice(value, number);
        } catch (final IllegalArgumentException exception) {
            return null;
        }
    }

    private static Command.Choice toDoubleChoice(final String value) {
        try {
            final double number = Double.parseDouble(value);

            if (!Double.isFinite(number) || isOutOfRange(number)) {
                return null;
            }

            return new Command.Choice(value, number);
        } catch (final IllegalArgumentException exception) {
            return null;
        }
    }

    private static boolean isOutOfRange(final double number) {
        if (number < OptionData.MIN_NEGATIVE_NUMBER) {
            return true;
        }

        if (number > OptionData.MAX_POSITIVE_NUMBER) {
            return true;
        }

        return false;
    }
}