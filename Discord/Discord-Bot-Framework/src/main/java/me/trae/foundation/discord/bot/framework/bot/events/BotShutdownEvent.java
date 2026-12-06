package me.trae.foundation.discord.bot.framework.bot.events;

import lombok.Getter;
import me.trae.foundation.discord.bot.framework.Bot;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.events.Event;

@Getter
public final class BotShutdownEvent extends Event {

    private final Bot bot;

    public BotShutdownEvent(final JDA api, final Bot bot) {
        super(api);

        this.bot = bot;
    }
}