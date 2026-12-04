package me.trae.foundation.database.redis.lock;

import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.SetArgs;
import lombok.AllArgsConstructor;
import me.trae.foundation.database.concurrency.DistributedLock;
import me.trae.foundation.database.redis.driver.RedisDriver;
import me.trae.foundation.database.redis.script.RedisScript;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

@AllArgsConstructor
public final class RedisLockBackend implements DistributedLock.Backend {

    private static final RedisScript RELEASE = new RedisScript(
            """
                    if redis.call('GET', KEYS[1]) == ARGV[1] then
                        return redis.call('DEL', KEYS[1])
                    end
                    
                    return 0
                    """
    );

    private static final RedisScript RENEW = new RedisScript(
            """
                    if redis.call('GET', KEYS[1]) == ARGV[1] then
                        return redis.call('PEXPIRE', KEYS[1], ARGV[2])
                    end
                    
                    return 0
                    """
    );

    private final RedisDriver redisDriver;

    @Override
    public boolean acquire(final String key, final UUID token, final long leaseMillis) {
        return "OK".equals(this.redisDriver.getCommands().set(key, this.encode(token), SetArgs.Builder.nx().px(leaseMillis)));
    }

    @Override
    public boolean release(final String key, final UUID token) {
        final Long result = RELEASE.execute(this.redisDriver, ScriptOutputType.INTEGER, new String[]{key}, this.encode(token));

        return result == 1L;
    }

    @Override
    public boolean renew(final String key, final UUID token, final long leaseMillis) {
        final Long result = RENEW.execute(this.redisDriver, ScriptOutputType.INTEGER, new String[]{key}, this.encode(token), Long.toString(leaseMillis).getBytes(StandardCharsets.US_ASCII));

        return result == 1L;
    }

    private byte[] encode(final UUID token) {
        return ByteBuffer.allocate(16).putLong(token.getMostSignificantBits()).putLong(token.getLeastSignificantBits()).array();
    }
}