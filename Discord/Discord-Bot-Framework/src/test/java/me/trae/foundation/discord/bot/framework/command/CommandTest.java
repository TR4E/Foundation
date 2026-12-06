package me.trae.foundation.discord.bot.framework.command;

import me.trae.foundation.discord.bot.framework.command.argument.Argument;
import me.trae.foundation.discord.bot.framework.command.argument.ArgumentState;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.interactions.InteractionContextType;
import net.dv8tion.jda.api.interactions.commands.build.OptionData;
import net.dv8tion.jda.api.interactions.commands.build.SlashCommandData;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandData;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandGroupData;
import org.junit.jupiter.api.Test;
import org.mockito.MockMakers;

import java.util.Collection;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

final class CommandTest {

    @Test
    void rejectsDirectPublicationOfANonRootCommand() {
        final Command<?> child = new TestCommand<Root>("status") {};

        assertThrows(IllegalStateException.class, child::toSlashCommandData);
    }

    @Test
    void childlessRootPublishesGuildContextAndOrdersRequiredOptionsFirst() {
        final Root root = new Root(List.of(
                Argument.string("optional_first", "Optional first", ArgumentState.OPTIONAL),
                Argument.string("required_first", "Required first", ArgumentState.REQUIRED),
                Argument.string("optional_second", "Optional second", ArgumentState.OPTIONAL),
                Argument.string("required_second", "Required second", ArgumentState.REQUIRED)
        ));

        final SlashCommandData data = root.toSlashCommandData();

        assertEquals(Set.of(InteractionContextType.GUILD), data.getContexts());
        assertEquals(List.of("required_first", "required_second", "optional_first", "optional_second"), data.getOptions().stream().map(OptionData::getName).toList());
    }

    @Test
    void publishesLeafChildrenAsSubcommandsAndBranchesAsGroups() {
        final Root root = new Root();
        final Command<?> status = new TestCommand<Root>("status") {};
        final Command<?> group = new TestCommand<Root>("server") {};
        final Command<?> restart = new TestCommand<Root>("restart") {};

        root.getChildCommandMap().put("status", status);
        root.getChildCommandMap().put("server", group);
        group.getChildCommandMap().put("restart", restart);

        final SlashCommandData data = root.toSlashCommandData();

        assertEquals(List.of("status"), data.getSubcommands().stream().map(SubcommandData::getName).toList());
        assertEquals(List.of("server"), data.getSubcommandGroups().stream().map(SubcommandGroupData::getName).toList());
        assertEquals(List.of("restart"), data.getSubcommandGroups().getFirst().getSubcommands().stream().map(SubcommandData::getName).toList());
    }

    @Test
    void rejectsChildrenOfGroupedSubcommands() {
        final Root root = new Root();
        final Command<?> group = new TestCommand<Root>("server") {};
        final Command<?> subcommand = new TestCommand<Root>("status") {};

        root.getChildCommandMap().put("server", group);
        group.getChildCommandMap().put("status", subcommand);
        subcommand.getChildCommandMap().put("details", new TestCommand<Root>("details") {});

        assertThrows(IllegalStateException.class, root::toSlashCommandData);
    }

    @Test
    void rejectsArgumentsOnRootsAndGroupsThatHaveChildren() {
        final Argument argument = Argument.string("mode", "Mode", ArgumentState.OPTIONAL);
        final Root rootWithArguments = new Root(List.of(argument));
        final Root root = new Root();
        final Command<?> groupWithArguments = new TestCommand<Root>("server", List.of(argument)) {};
        final Command<?> child = new TestCommand<Root>("status") {};

        rootWithArguments.getChildCommandMap().put("status", child);
        root.getChildCommandMap().put("server", groupWithArguments);
        groupWithArguments.getChildCommandMap().put("status", child);

        assertThrows(IllegalStateException.class, rootWithArguments::toSlashCommandData);
        assertThrows(IllegalStateException.class, root::toSlashCommandData);
    }

    @Test
    void guildAllowlistAllowsNullSetButRequiresAnAllowedGuildForASet() {
        final Command<?> command = new TestCommand<Object>("restricted") {

            @Override
            public Set<String> getAllowedGuildIds() {
                return Set.of("123");
            }
        };

        final Guild guild = mock(Guild.class, withSettings().mockMaker(MockMakers.PROXY));

        when(guild.getId()).thenReturn("123", "456");

        assertTrue(new Root().isAllowedGuild(null));
        assertFalse(command.isAllowedGuild(null));
        assertTrue(command.isAllowedGuild(guild));
        assertFalse(command.isAllowedGuild(guild));
    }

    @Test
    void permissionsAllowNullSetButRequireAtLeastOneMatchForASet() {
        final Command<?> command = new TestCommand<Object>("restricted") {

            @Override
            public Set<Permission> getRequiredPermissions() {
                return Set.of(Permission.MANAGE_SERVER, Permission.MANAGE_ROLES);
            }
        };

        final Member permittedMember = mock(Member.class, withSettings().mockMaker(MockMakers.PROXY));
        final Member otherMember = mock(Member.class, withSettings().mockMaker(MockMakers.PROXY));

        when(permittedMember.hasPermission(Permission.MANAGE_ROLES)).thenReturn(true);

        assertTrue(new Root().hasRequiredPermissions(null));
        assertFalse(command.hasRequiredPermissions(null));
        assertTrue(command.hasRequiredPermissions(permittedMember));
        assertFalse(command.hasRequiredPermissions(otherMember));
    }

    private static final class Root extends TestCommand<Object> {

        private Root(final Collection<Argument> arguments) {
            super("admin", arguments);
        }

        private Root() {
            super("admin");
        }
    }
}