package me.trae.foundation.discord.bot.framework.command;

import lombok.Getter;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;

@Getter
public final class CommandService {

    private static final int MAXIMUM_DEPTH = 3;

    private final List<Command<?>> commandList = new ArrayList<>();
    private final LinkedHashMap<String, Command<?>> rootCommandMap = new LinkedHashMap<>();

    public void register(final Command<?> command) {
        this.commandList.add(command);
    }

    public void unregister(final Command<?> command) {
        this.commandList.remove(command);

        if (command.isRoot()) {
            this.rootCommandMap.remove(command.getLabel().toLowerCase(Locale.ROOT));
        }
    }

    public void build() {
        this.rootCommandMap.clear();

        this.commandList.forEach(command -> command.getChildCommandMap().clear());

        for (final Command<?> command : List.copyOf(this.commandList)) {
            if (command.isRoot()) {
                requireAbsent(this.rootCommandMap.put(command.getLabel().toLowerCase(Locale.ROOT), command), command);
                continue;
            }

            final Command<?> parentCommand = resolveParentCommand(command);
            if (parentCommand == null) {
                throw new IllegalStateException("%s declares %s as its parent, which is not a command".formatted(command.getLabel(), command.getParentType().getName()));
            }

            requireAbsent(parentCommand.getChildCommandMap().put(command.getLabel().toLowerCase(Locale.ROOT), command), command);
        }

        this.commandList.forEach(CommandService::requireReachableRoot);
    }

    public Command<?> resolveCommand(final String label, final String groupName, final String subcommandName) {
        final Command<?> rootCommand = this.rootCommandMap.get(label.toLowerCase(Locale.ROOT));
        if (rootCommand == null) {
            return null;
        }

        if (subcommandName == null) {
            return rootCommand;
        }

        if (groupName == null) {
            return rootCommand.getChildCommandMap().get(subcommandName.toLowerCase(Locale.ROOT));
        }

        final Command<?> groupCommand = rootCommand.getChildCommandMap().get(groupName.toLowerCase(Locale.ROOT));
        if (groupCommand == null) {
            return null;
        }

        return groupCommand.getChildCommandMap().get(subcommandName.toLowerCase(Locale.ROOT));
    }

    private static Command<?> resolveParentCommand(final Command<?> command) {
        try {
            return command.getParentCommand();
        } catch (final RuntimeException exception) {
            throw new IllegalStateException("%s declares %s as its parent, which the injector cannot resolve".formatted(command.getLabel(), command.getParentType().getName()), exception);
        }
    }

    private static void requireAbsent(final Command<?> previousCommand, final Command<?> command) {
        if (previousCommand == null) {
            return;
        }

        throw new IllegalStateException("%s and %s both use the label %s".formatted(previousCommand.getClass().getSimpleName(), command.getClass().getSimpleName(), command.getLabel()));
    }

    private static void requireReachableRoot(final Command<?> command) {
        Command<?> currentCommand = command;

        for (int depth = 0; depth < MAXIMUM_DEPTH && currentCommand != null; depth++) {
            if (currentCommand.isRoot()) {
                return;
            }

            currentCommand = resolveParentCommand(currentCommand);
        }

        throw new IllegalStateException("%s has no root within the maximum command depth of %s".formatted(command.getLabel(), MAXIMUM_DEPTH));
    }
}