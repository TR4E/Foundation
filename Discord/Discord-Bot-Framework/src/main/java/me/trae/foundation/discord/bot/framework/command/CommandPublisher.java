package me.trae.foundation.discord.bot.framework.command;

import lombok.CustomLog;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.interactions.commands.build.SlashCommandData;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@CustomLog
public final class CommandPublisher {

    public void publish(final JDA jda, final Collection<Command<?>> rootCommands) {
        final List<SlashCommandData> globalCommandDataList = new ArrayList<>();

        final Map<String, List<SlashCommandData>> guildCommandDataMap = new HashMap<>();

        for (final Command<?> rootCommand : rootCommands) {
            final SlashCommandData slashCommandData = rootCommand.toSlashCommandData();

            final Set<String> allowedGuildIds = rootCommand.getAllowedGuildIds();
            if (allowedGuildIds == null) {
                globalCommandDataList.add(slashCommandData);
                continue;
            }

            allowedGuildIds.forEach(guildId -> guildCommandDataMap.computeIfAbsent(guildId, _ -> new ArrayList<>()).add(slashCommandData));
        }

        jda.updateCommands().addCommands(globalCommandDataList).queue(_ -> LOGGER.info("Published {} global commands", globalCommandDataList.size()), throwable -> LOGGER.error("Failed to publish global commands", throwable));

        guildCommandDataMap.forEach((guildId, commandDataList) -> this.publishGuild(jda, guildId, commandDataList));
    }

    private void publishGuild(final JDA jda, final String guildId, final List<SlashCommandData> commandDataList) {
        final Guild guild = jda.getGuildById(guildId);

        if (guild == null) {
            LOGGER.warn("Cannot publish {} commands, guild {} is unavailable", commandDataList.size(), guildId);
            return;
        }

        guild.updateCommands().addCommands(commandDataList).queue(_ -> LOGGER.info("Published {} commands to {}", commandDataList.size(), guild.getName()), throwable -> LOGGER.error("Failed to publish commands to {}", guild.getName(), throwable));
    }
}