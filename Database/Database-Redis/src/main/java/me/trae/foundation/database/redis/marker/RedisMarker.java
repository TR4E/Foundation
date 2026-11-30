package me.trae.foundation.database.redis.marker;

import io.lettuce.core.KeyValue;
import io.lettuce.core.ScriptOutputType;
import lombok.AllArgsConstructor;
import lombok.Getter;
import me.trae.foundation.database.api.marker.SharedMarker;
import me.trae.foundation.database.redis.driver.RedisDriver;
import me.trae.foundation.database.redis.script.RedisScript;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

@AllArgsConstructor
@Getter
public final class RedisMarker implements SharedMarker {

    private static final RedisScript CLAIM = new RedisScript("""
            if not redis.call('SET', KEYS[1], ARGV[1], 'NX', 'PX', ARGV[2]) then return 0 end
            redis.call('DEL', KEYS[2])
            return 1
            """);
    private static final RedisScript RELEASE = new RedisScript("""
            if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end
            if ARGV[3] then redis.call('SET', KEYS[2], ARGV[3], 'PX', ARGV[2]) end
            return redis.call('DEL', KEYS[1])
            """);

    private static final Duration POLL = Duration.ofMillis(5);
    private static final Duration RESULT_TTL = Duration.ofSeconds(2);

    private final RedisDriver driver;

    @Override
    public boolean claim(final String key, final Duration lease) {
        return this.claim(key, lease, this.driver.getInstanceId());
    }

    @Override
    public Consumer<String> claimLease(final String key, final Duration lease) {
        final String token = UUID.randomUUID().toString();

        return this.claim(key, lease, token) ? payload -> this.release(key, token, payload) : null;
    }

    @Override
    public Optional<String> await(final String key, final Duration timeout) {
        final long deadline = System.currentTimeMillis() + timeout.toMillis();

        while (System.currentTimeMillis() < deadline) {
            final List<KeyValue<String, String>> values = this.driver.getCommands().mget(this.resultKey(key), this.claimKey(key));

            if (values.getFirst().hasValue()) {
                return Optional.of(values.getFirst().getValue());
            }

            if (!values.get(1).hasValue() || !this.sleep()) {
                return Optional.empty();
            }
        }

        return Optional.empty();
    }

    @Override
    public void release(final String key, final String payload) {
        this.release(key, this.driver.getInstanceId(), payload);
    }

    @Override
    public void release(final String key) {
        this.release(key, this.driver.getInstanceId(), null);
    }

    private boolean claim(final String key, final Duration lease, final String token) {
        final Long claimed = CLAIM.execute(
                this.driver,
                ScriptOutputType.INTEGER,
                this.keys(key),
                token,
                Long.toString(lease.toMillis())
        );

        return claimed == 1L;
    }

    private void release(final String key, final String token, final String payload) {
        final String[] arguments = payload == null ? new String[]{token} : new String[]{token, Long.toString(RESULT_TTL.toMillis()), payload};
        RELEASE.execute(this.driver, ScriptOutputType.INTEGER, this.keys(key), arguments);
    }

    private String[] keys(final String key) {
        return new String[]{this.claimKey(key), this.resultKey(key)};
    }

    private boolean sleep() {
        try {
            Thread.sleep(POLL);

            return true;
        } catch (final InterruptedException exception) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private String claimKey(final String key) {
        return key + ":claim";
    }

    private String resultKey(final String key) {
        return key + ":result";
    }
}