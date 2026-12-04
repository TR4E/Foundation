package me.trae.foundation.database.redis.script;

import io.lettuce.core.RedisNoScriptException;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.api.sync.RedisCommands;
import lombok.RequiredArgsConstructor;
import me.trae.foundation.database.redis.driver.RedisDriver;

@RequiredArgsConstructor
public final class RedisScript {

    private final String source;

    private volatile String sha;

    public <Result> Result execute(final RedisDriver redisDriver, final ScriptOutputType scriptOutputType, final String[] keyArray, final byte[]... argumentArray) {
        final RedisCommands<String, byte[]> commands = redisDriver.getCommands();

        if (this.sha == null) {
            this.sha = commands.digest(this.source);
        }

        try {
            return commands.evalsha(this.sha, scriptOutputType, keyArray, argumentArray);
        } catch (final RedisNoScriptException exception) {
            return commands.eval(this.source, scriptOutputType, keyArray, argumentArray);
        }
    }
}