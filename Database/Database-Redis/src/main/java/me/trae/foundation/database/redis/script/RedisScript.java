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

    private volatile RedisScript guarded;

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

    public <Result> Result executeGuarded(final RedisDriver redisDriver, final ScriptOutputType scriptOutputType, final String[] keyArray, final byte[]... argumentArray) {
        final RedisDriver.LockContext lockContext = redisDriver.getLockContext();
        if (lockContext == null) {
            return this.execute(redisDriver, scriptOutputType, keyArray, argumentArray);
        }

        if (this.guarded == null) {
            this.guarded = new RedisScript("""
                    if redis.call('GET', KEYS[1]) ~= ARGV[1] then
                        return redis.error_reply('Distributed lock lease lost')
                    end
                    table.remove(KEYS, 1)
                    table.remove(ARGV, 1)
                    """ + this.source);
        }

        final String[] keys = new String[keyArray.length + 1];
        keys[0] = lockContext.key();
        System.arraycopy(keyArray, 0, keys, 1, keyArray.length);

        final byte[][] arguments = new byte[argumentArray.length + 1][];
        arguments[0] = lockContext.token();
        System.arraycopy(argumentArray, 0, arguments, 1, argumentArray.length);

        return this.guarded.execute(redisDriver, scriptOutputType, keys, arguments);
    }
}