package me.trae.foundation.discord.bot.framework.command;

import lombok.AllArgsConstructor;
import lombok.Getter;
import me.trae.foundation.discord.bot.framework.command.argument.Argument;
import me.trae.foundation.discord.bot.framework.command.argument.ArgumentState;
import me.trae.foundation.injector.api.Injector;
import me.trae.foundation.utilities.UtilGeneric;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.interactions.InteractionContextType;
import net.dv8tion.jda.api.interactions.commands.DefaultMemberPermissions;
import net.dv8tion.jda.api.interactions.commands.build.Commands;
import net.dv8tion.jda.api.interactions.commands.build.OptionData;
import net.dv8tion.jda.api.interactions.commands.build.SlashCommandData;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandData;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandGroupData;

import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Optional;
import java.util.Set;

@AllArgsConstructor
@Getter
public abstract class Command<Parent> {

    @SuppressWarnings("unchecked")
    private final Class<Parent> parentType = (Class<Parent>) UtilGeneric.getGenericParameter(this.getClass(), Command.class, 0);

    private final LinkedHashMap<String, Command<?>> childCommandMap = new LinkedHashMap<>();

    private final String label, description;
    private final Set<String> aliases;

    public final Parent getParent() {
        return Injector.INSTANCE.get(this.parentType);
    }

    public final boolean isRoot() {
        return !Command.class.isAssignableFrom(this.parentType);
    }

    public final Command<?> getParentCommand() {
        return Command.class.isInstance(this.getParent()) ? Command.class.cast(this.getParent()) : null;
    }

    public Collection<Argument> getArguments() {
        return Collections.emptyList();
    }

    public boolean isGuildOnly() {
        return true;
    }

    public Set<String> getAllowedGuildIds() {
        return null;
    }

    public Set<Permission> getRequiredPermissions() {
        return null;
    }

    public DefaultMemberPermissions getDefaultPermissions() {
        return DefaultMemberPermissions.ENABLED;
    }

    public final Optional<Argument> getArgument(final String name) {
        if (name == null) {
            return Optional.empty();
        }

        return this.getArguments().stream().filter(argument -> argument.getName().equalsIgnoreCase(name)).findFirst();
    }

    public final boolean isAllowedGuild(final Guild guild) {
        final Set<String> allowedGuildIds = this.getAllowedGuildIds();
        if (allowedGuildIds == null) {
            return true;
        }

        if (guild == null) {
            return false;
        }

        if (!allowedGuildIds.contains(guild.getId())) {
            return false;
        }

        return true;
    }

    public final boolean hasRequiredPermissions(final Member member) {
        final Set<Permission> requiredPermissions = this.getRequiredPermissions();
        if (requiredPermissions == null) {
            return true;
        }

        if (member == null) {
            return false;
        }

        return requiredPermissions.stream().anyMatch(member::hasPermission);
    }

    public final SlashCommandData toSlashCommandData() {
        if (!this.isRoot()) {
            throw new IllegalStateException(this.label + " is not a root command");
        }

        final SlashCommandData slashCommandData = Commands.slash(this.label, this.description).setDefaultPermissions(this.getDefaultPermissions());

        if (this.isGuildOnly()) {
            slashCommandData.setContexts(InteractionContextType.GUILD);
        }

        if (this.childCommandMap.isEmpty()) {
            slashCommandData.addOptions(this.toOptionData());

            return slashCommandData;
        }

        this.requireNoArguments();

        for (final Command<?> childCommand : this.childCommandMap.values()) {
            if (childCommand.getChildCommandMap().isEmpty()) {
                slashCommandData.addSubcommands(childCommand.toSubcommandData());
            } else {
                slashCommandData.addSubcommandGroups(childCommand.toGroupData());
            }
        }

        return slashCommandData;
    }

    public abstract void execute(final SlashCommandInteractionEvent event);

    private SubcommandGroupData toGroupData() {
        this.requireNoArguments();

        final SubcommandGroupData subcommandGroupData = new SubcommandGroupData(this.label, this.description);

        for (final Command<?> childCommand : this.childCommandMap.values()) {
            if (!childCommand.getChildCommandMap().isEmpty()) {
                throw new IllegalStateException("%s exceeds the maximum command depth of 3".formatted(childCommand.getLabel()));
            }

            subcommandGroupData.addSubcommands(childCommand.toSubcommandData());
        }

        return subcommandGroupData;
    }

    private SubcommandData toSubcommandData() {
        return new SubcommandData(this.label, this.description).addOptions(this.toOptionData());
    }

    private Collection<OptionData> toOptionData() {
        return this.getArguments().stream()
                .sorted(Comparator.comparing(argument -> argument.getState() != ArgumentState.REQUIRED))
                .map(Argument::toData)
                .toList();
    }

    private void requireNoArguments() {
        if (this.getArguments().isEmpty()) {
            return;
        }

        throw new IllegalStateException("%s cannot declare both arguments and subcommands".formatted(this.label));
    }
}