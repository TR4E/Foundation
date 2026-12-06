package me.trae.foundation.discord.bot.framework.config.events;

import lombok.Getter;
import me.trae.foundation.discord.bot.framework.Bot;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.events.Event;

@Getter
public final class ConfigReloadEvent extends Event {

    private final Bot bot;
    private final Class<?> configurationClass;

    public ConfigReloadEvent(final JDA api, final Bot bot, final Class<?> configurationClass) {
        super(api);

        this.bot = bot;
        this.configurationClass = configurationClass;
    }
}