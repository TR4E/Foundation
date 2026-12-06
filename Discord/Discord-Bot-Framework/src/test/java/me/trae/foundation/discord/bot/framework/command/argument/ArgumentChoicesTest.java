package me.trae.foundation.discord.bot.framework.command.argument;

import net.dv8tion.jda.api.interactions.commands.Command;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ArgumentChoicesTest {

    private static final String NAME = "value";
    private static final String DESCRIPTION = "Value to use";

    @Test
    void mapsStringsToChoiceNamesAndValues() {
        final List<String> values = List.of("staging", "production");
        final Argument argument = Argument.string(NAME, DESCRIPTION, ArgumentState.OPTIONAL);

        final List<Command.Choice> choices = argument.toChoices(values);

        assertEquals(List.of(OptionType.STRING, OptionType.STRING), choices.stream().map(Command.Choice::getType).toList());
        assertEquals(values, choices.stream().map(Command.Choice::getName).toList());
        assertEquals(values, choices.stream().map(Command.Choice::getAsString).toList());
    }

    @Test
    void mapsIntegersToLongChoices() {
        final Argument argument = Argument.integer(NAME, DESCRIPTION, ArgumentState.OPTIONAL);

        final List<Command.Choice> choices = argument.toChoices(List.of("5"));

        assertEquals(1, choices.size());

        final Command.Choice choice = choices.getFirst();

        assertEquals(OptionType.INTEGER, choice.getType());
        assertEquals("5", choice.getName());
        assertEquals(5L, choice.getAsLong());
    }

    @Test
    void mapsNumbersToDoubleChoices() {
        final Argument argument = Argument.number(NAME, DESCRIPTION, ArgumentState.OPTIONAL);

        final List<Command.Choice> choices = argument.toChoices(List.of("1.5"));

        assertEquals(1, choices.size());

        final Command.Choice choice = choices.getFirst();

        assertEquals(OptionType.NUMBER, choice.getType());
        assertEquals("1.5", choice.getName());
        assertEquals(1.5, choice.getAsDouble());
    }

    @Test
    void dropsUnparseableNumbersAndKeepsValidChoicesInOrder() {
        final Argument integer = Argument.integer(NAME, DESCRIPTION, ArgumentState.OPTIONAL);
        final Argument number = Argument.number(NAME, DESCRIPTION, ArgumentState.OPTIONAL);

        final List<Command.Choice> integerChoices = integer.toChoices(List.of("7", "invalid", "1.5", "-2"));
        final List<Command.Choice> numberChoices = number.toChoices(List.of("3.5", "invalid", "-0.25"));

        assertEquals(List.of("7", "-2"), integerChoices.stream().map(Command.Choice::getName).toList());
        assertEquals(List.of(7L, -2L), integerChoices.stream().map(Command.Choice::getAsLong).toList());
        assertEquals(List.of("3.5", "-0.25"), numberChoices.stream().map(Command.Choice::getName).toList());
        assertEquals(List.of(3.5, -0.25), numberChoices.stream().map(Command.Choice::getAsDouble).toList());
    }

    @Test
    void mapsEmptyInputToAnEmptyChoiceList() {
        final Argument argument = Argument.string(NAME, DESCRIPTION, ArgumentState.OPTIONAL);

        assertTrue(argument.toChoices(Collections.emptyList()).isEmpty());
    }

    @Test
    void dropsIntegersOutsideTheLongRangeAndKeepsNeighboursInOrder() {
        final List<Command.Choice> choices = ArgumentChoices.toChoices(OptionType.INTEGER, List.of("3", "9223372036854775808", "-2"));

        assertEquals(List.of(3L, -2L), choices.stream().map(Command.Choice::getAsLong).toList());
    }

    @Test
    void dropsNaNAndInfinityWhileKeepingFiniteNumbers() {
        final List<Command.Choice> choices = ArgumentChoices.toChoices(OptionType.NUMBER, List.of("1.5", "NaN", "Infinity", "-0.25"));

        assertEquals(List.of(1.5, -0.25), choices.stream().map(Command.Choice::getAsDouble).toList());
    }

    @Test
    void dropsOverlongStringsAndKeepsShorterChoicesInOrder() {
        final List<Command.Choice> choices = ArgumentChoices.toChoices(OptionType.STRING, List.of("staging", "a".repeat(101), "production"));

        assertEquals(List.of("staging", "production"), choices.stream().map(Command.Choice::getAsString).toList());
    }

    @Test
    void returnsAnEmptyListWhenEveryValueIsInvalid() {
        final List<Command.Choice> choices = ArgumentChoices.toChoices(OptionType.NUMBER, List.of("invalid", "NaN", "Infinity"));

        assertTrue(choices.isEmpty());
    }

    @Test
    void dropsIntegersAboveTheDiscordLimit() {
        final List<Command.Choice> choices = ArgumentChoices.toChoices(OptionType.INTEGER, List.of("9007199254740992", "5"));

        assertEquals(List.of(5L), choices.stream().map(Command.Choice::getAsLong).toList());
    }

    @Test
    void dropsIntegersBelowTheDiscordLimit() {
        final List<Command.Choice> choices = ArgumentChoices.toChoices(OptionType.INTEGER, List.of("5", "-9007199254740992"));

        assertEquals(List.of(5L), choices.stream().map(Command.Choice::getAsLong).toList());
    }

    @Test
    void keepsBothIntegerBoundaryValues() {
        final List<Command.Choice> choices = ArgumentChoices.toChoices(OptionType.INTEGER, List.of("9007199254740991", "-9007199254740991"));

        assertEquals(List.of(9007199254740991L, -9007199254740991L), choices.stream().map(Command.Choice::getAsLong).toList());
    }

    @Test
    void dropsFiniteNumbersAboveTheDiscordLimit() {
        final List<Command.Choice> choices = ArgumentChoices.toChoices(OptionType.NUMBER, List.of("1e300", "1.5"));

        assertEquals(List.of(1.5), choices.stream().map(Command.Choice::getAsDouble).toList());
    }

    @Test
    void keepsTheUpperNumberBoundaryValue() {
        final List<Command.Choice> choices = ArgumentChoices.toChoices(OptionType.NUMBER, List.of("9007199254740991"));

        assertEquals(List.of(9007199254740991.0), choices.stream().map(Command.Choice::getAsDouble).toList());
    }
}