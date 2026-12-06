package me.trae.foundation.discord.bot.framework.command.argument;

import net.dv8tion.jda.api.interactions.AutoCompleteQuery;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.build.OptionData;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ArgumentTest {

    private static final String NAME = "value";
    private static final String DESCRIPTION = "Value to use";

    @ParameterizedTest
    @MethodSource("plainArguments")
    void factoriesPublishTheirOptionTypeWithoutAutocomplete(final OptionType type, final Argument argument) {
        final OptionData optionData = argument.toData();

        assertEquals(type, argument.getOptionType());
        assertEquals(type, optionData.getType());
        assertEquals(NAME, optionData.getName());
        assertEquals(DESCRIPTION, optionData.getDescription());
        assertFalse(optionData.isRequired());
        assertFalse(optionData.isAutoComplete());
        assertNull(argument.getAutoComplete());
    }

    @Test
    void requiredStateIsPublishedWithoutAutocomplete() {
        final OptionData optionData = Argument.string(NAME, DESCRIPTION, ArgumentState.REQUIRED).toData();

        assertTrue(optionData.isRequired());
        assertFalse(optionData.isAutoComplete());
    }

    @ParameterizedTest
    @MethodSource("argumentsWithAutocomplete")
    void functionsEnableAutocompleteAndSuppliersIgnoreTheQuery(final OptionType type, final Argument functionArgument, final Argument supplierArgument, final Function<AutoCompleteQuery, List<String>> function) {
        final OptionData functionData = functionArgument.toData();
        final OptionData supplierData = supplierArgument.toData();

        assertEquals(type, functionData.getType());
        assertEquals(type, supplierData.getType());
        assertTrue(functionData.isRequired());
        assertFalse(supplierData.isRequired());
        assertTrue(functionData.isAutoComplete());
        assertTrue(supplierData.isAutoComplete());
        assertSame(function, functionArgument.getAutoComplete());
        assertEquals(List.of("suggestion"), supplierArgument.getAutoComplete().apply(null));
    }

    private static Stream<Arguments> plainArguments() {
        return Stream.of(
                Arguments.of(OptionType.STRING, Argument.string(NAME, DESCRIPTION, ArgumentState.OPTIONAL)),
                Arguments.of(OptionType.INTEGER, Argument.integer(NAME, DESCRIPTION, ArgumentState.OPTIONAL)),
                Arguments.of(OptionType.NUMBER, Argument.number(NAME, DESCRIPTION, ArgumentState.OPTIONAL)),
                Arguments.of(OptionType.BOOLEAN, Argument.bool(NAME, DESCRIPTION, ArgumentState.OPTIONAL)),
                Arguments.of(OptionType.USER, Argument.user(NAME, DESCRIPTION, ArgumentState.OPTIONAL)),
                Arguments.of(OptionType.CHANNEL, Argument.channel(NAME, DESCRIPTION, ArgumentState.OPTIONAL)),
                Arguments.of(OptionType.ROLE, Argument.role(NAME, DESCRIPTION, ArgumentState.OPTIONAL)),
                Arguments.of(OptionType.MENTIONABLE, Argument.mentionable(NAME, DESCRIPTION, ArgumentState.OPTIONAL)),
                Arguments.of(OptionType.ATTACHMENT, Argument.attachment(NAME, DESCRIPTION, ArgumentState.OPTIONAL))
        );
    }

    private static Stream<Arguments> argumentsWithAutocomplete() {
        final Function<AutoCompleteQuery, List<String>> function = query -> List.of(query.getValue());
        final Supplier<List<String>> supplier = () -> List.of("suggestion");

        return Stream.of(
                Arguments.of(OptionType.STRING, Argument.string(NAME, DESCRIPTION, ArgumentState.REQUIRED, function), Argument.string(NAME, DESCRIPTION, ArgumentState.OPTIONAL, supplier), function),
                Arguments.of(OptionType.INTEGER, Argument.integer(NAME, DESCRIPTION, ArgumentState.REQUIRED, function), Argument.integer(NAME, DESCRIPTION, ArgumentState.OPTIONAL, supplier), function),
                Arguments.of(OptionType.NUMBER, Argument.number(NAME, DESCRIPTION, ArgumentState.REQUIRED, function), Argument.number(NAME, DESCRIPTION, ArgumentState.OPTIONAL, supplier), function)
        );
    }
}