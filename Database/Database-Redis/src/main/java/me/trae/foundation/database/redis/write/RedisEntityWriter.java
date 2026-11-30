package me.trae.foundation.database.redis.write;

import io.lettuce.core.ScriptOutputType;
import lombok.Getter;
import me.trae.foundation.database.api.exception.VersionConflictException;
import me.trae.foundation.database.api.property.Property;
import me.trae.foundation.database.api.write.Write;
import me.trae.foundation.database.api.write.WriteKind;
import me.trae.foundation.database.api.write.WriteResult;
import me.trae.foundation.database.api.write.change.Change;
import me.trae.foundation.database.api.write.change.ChangeType;
import me.trae.foundation.database.api.write.change.Decrement;
import me.trae.foundation.database.redis.codec.ValueCodec;
import me.trae.foundation.database.redis.driver.RedisDriver;
import me.trae.foundation.database.redis.event.RedisEvents;
import me.trae.foundation.database.redis.script.RedisScript;
import me.trae.foundation.database.redis.storage.RedisEntityStorage;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.ListIterator;

@Getter
public final class RedisEntityWriter {

    private static final RedisScript WRITE = new RedisScript("""
            local kind = ARGV[4]
            local expected = tonumber(ARGV[1])
            local operations = ARGV[6]
            local guarded = string.find(operations, 'D', 1, true)
            local commutative = not string.find(operations, '[^ID]')
            local raw = redis.call('HGET', KEYS[1], 'version')
            local version = tonumber(raw) or 0
            if not raw and kind ~= 'SAVE' and redis.call('HLEN', KEYS[1]) == 0 then return {0, ''} end
            if expected > 0 and version == 0 then
                redis.call('HSET', KEYS[1], 'version', expected)
                version = expected
            end
            if expected > 0 and version ~= expected and not commutative then return {-1, ''} end
            if guarded and #operations == 1 then
                local delta, floor = string.match(ARGV[8], '(-?%d+):(-?%d+)')
                local base = tonumber(redis.call('HGET', KEYS[1], ARGV[7])) or 0
                if base >= 9007199254740992 or base <= -9007199254740992 then return {-3, ''} end
                if base - tonumber(delta) < tonumber(floor) then return {-2, ''} end
            elseif guarded then
                local projected = {}
                local index = 7
                local slot = 1
                while index <= #ARGV do
                    local marker = string.byte(operations, slot)
                    local column = ARGV[index]
                    local value = ARGV[index + 1]
                    if marker == 83 then
                        projected[column] = tonumber(value)
                    elseif marker == 85 then
                        projected[column] = 0
                    elseif marker == 73 then
                        local base = projected[column]
                        if base == nil then base = tonumber(redis.call('HGET', KEYS[1], column)) or 0 end
                        projected[column] = base + tonumber(value)
                    elseif marker == 68 then
                        local delta, floor = string.match(value, '(-?%d+):(-?%d+)')
                        local base = projected[column]
                        if base == nil then base = tonumber(redis.call('HGET', KEYS[1], column)) or 0 end
                        if base >= 9007199254740992 or base <= -9007199254740992 then return {-3, ''} end
                        if base - tonumber(delta) < tonumber(floor) then return {-2, ''} end
                        projected[column] = base - tonumber(delta)
                    end
                    index = index + 2
                    slot = slot + 1
                end
            end
            local counter = ''
            if #operations == 1 then
                local column = ARGV[7]
                local value = ARGV[8]
                if operations == 'S' then
                    redis.call('HSET', KEYS[1], column, value)
                elseif operations == 'U' then
                    redis.call('HDEL', KEYS[1], column)
                else
                    if operations == 'D' then value = -tonumber(string.match(value, '(-?%d+):')) end
                    counter = redis.call('HINCRBY', KEYS[1], column, value)
                    if counter >= 9007199254740992 or counter <= -9007199254740992 then
                        counter = redis.call('HGET', KEYS[1], column)
                    end
                end
            elseif #operations > 1 and not string.find(operations, '[^S]') then
                redis.call('HSET', KEYS[1], unpack(ARGV, 7))
            elseif #operations > 1 then
                local sets = {}
                local setColumns = {}
                local removals = {}
                local removalColumns = {}
                local function flushSets()
                    if #sets > 0 then
                        redis.call('HSET', KEYS[1], unpack(sets))
                        sets = {}
                        setColumns = {}
                    end
                end
                local function flushRemovals()
                    if #removals > 0 then
                        redis.call('HDEL', KEYS[1], unpack(removals))
                        removals = {}
                        removalColumns = {}
                    end
                end
                local index = 7
                local slot = 1
                while index <= #ARGV do
                    local marker = string.byte(operations, slot)
                    local column = ARGV[index]
                    local value = ARGV[index + 1]
                    if marker == 83 then
                        if removalColumns[column] then flushRemovals() end
                        sets[#sets + 1] = column
                        sets[#sets + 1] = value
                        setColumns[column] = true
                    elseif marker == 85 then
                        if setColumns[column] then flushSets() end
                        removals[#removals + 1] = column
                        removalColumns[column] = true
                    else
                        if setColumns[column] then flushSets() end
                        if removalColumns[column] then flushRemovals() end
                        if marker == 73 then
                            counter = redis.call('HINCRBY', KEYS[1], column, value)
                            if counter >= 9007199254740992 or counter <= -9007199254740992 then counter = redis.call('HGET', KEYS[1], column) end
                        elseif marker == 68 then
                            counter = redis.call('HINCRBY', KEYS[1], column, -tonumber(string.match(value, '(-?%d+):')))
                            if counter >= 9007199254740992 or counter <= -9007199254740992 then counter = redis.call('HGET', KEYS[1], column) end
                        end
                    end
                    index = index + 2
                    slot = slot + 1
                end
                flushSets()
                flushRemovals()
            end
            local updated = redis.call('HINCRBY', KEYS[1], 'version', 1)
            if not raw and KEYS[3] then redis.call('DEL', KEYS[3]) end
            local ttl = tonumber(ARGV[2])
            if ttl > 0 then redis.call('PEXPIRE', KEYS[1], ttl) end
            redis.call('PUBLISH', KEYS[2], updated .. '\\n' .. ARGV[3] .. '\\n' .. ARGV[4] .. '\\n' .. ARGV[5])
            return {updated, counter}
            """);

    private static final RedisScript DELETE = new RedisScript("""
            local expected = tonumber(ARGV[2])
            if expected > 0 then
                local raw = redis.call('HGET', KEYS[1], 'version')
                if raw and tonumber(raw) ~= expected then return 0 end
            end
            if KEYS[3] then
                redis.call('SET', KEYS[3], ARGV[3])
                redis.call('DEL', KEYS[1], KEYS[4])
            else
                redis.call('DEL', KEYS[1])
            end
            redis.call('PUBLISH', KEYS[2], ARGV[1])
            return 1
            """);

    private static final String SET = "S";
    private static final String UNSET = "U";
    private static final String INCREMENT = "I";
    private static final String DECREMENT = "D";

    private static final int PAYLOAD_FIELD = 20;

    private final LinkedHashMap<String, Property<?, ?>> columnMap = new LinkedHashMap<>();

    private final RedisDriver driver;
    private final List<Property<?, ?>> properties;

    public RedisEntityWriter(final RedisDriver driver, final List<Property<?, ?>> properties) {
        this.driver = driver;
        this.properties = properties;

        properties.forEach(property -> this.columnMap.put(property.getColumn(), property));
    }

    public WriteResult apply(final String path, final String channel, final Write write, final Duration ttl) {
        final List<Change> changes = write.getChanges();

        final String[] arguments = new String[6 + changes.size() * 2];

        arguments[0] = String.valueOf(write.getExpectedVersion());
        arguments[1] = String.valueOf(ttl.toMillis());
        arguments[2] = this.driver.getInstanceId();
        arguments[3] = write.getKind().name();

        if (changes.size() == 1) {
            final Change change = changes.getFirst();
            final String value = this.encoded(change);
            arguments[4] = String.join("\t", change.getColumn(), eventType(change), eventValue(change, value));
            arguments[5] = marker(change);
            arguments[6] = change.getColumn();
            arguments[7] = value == null ? "" : value;
        } else {
            final StringBuilder payload = new StringBuilder(changes.size() * PAYLOAD_FIELD);
            final StringBuilder operations = new StringBuilder(changes.size());
            for (final ListIterator<Change> iterator = changes.listIterator(); iterator.hasNext(); ) {
                final int offset = 6 + iterator.nextIndex() * 2;
                final Change change = iterator.next();
                this.append(arguments, payload, change, offset);
                operations.append(marker(change));
            }

            arguments[4] = payload.toString();
            arguments[5] = operations.toString();
        }

        final String[] keys = write.getKind() == WriteKind.SAVE ? new String[]{path, channel, RedisEntityStorage.deletionKey(path)} : new String[]{path, channel};
        final List<Object> result = WRITE.execute(this.driver, ScriptOutputType.MULTI, keys, arguments);

        final long version = Long.class.cast(result.getFirst());

        if (version == -1) {
            throw new VersionConflictException("Write to %s expected version %s".formatted(path, write.getExpectedVersion()));
        }

        return new WriteResult(version, counter(result));
    }

    public void delete(final String path, final String channel, final long version) {
        this.delete(path, channel, version, null);
    }

    public void delete(final String path, final String channel, final long version, final String deletionToken) {
        final String[] keys = deletionToken == null ? new String[]{path, channel} : new String[]{path, channel, RedisEntityStorage.deletionKey(path), RedisEntityStorage.loadKey(path)};
        final String event = "%s\n%s\n%s\n".formatted(version, this.driver.getInstanceId(), WriteKind.DELETE);
        final Long deleted = DELETE.execute(this.driver, ScriptOutputType.INTEGER, keys, event, Long.toString(version), deletionToken == null ? "" : deletionToken);

        if (version <= 0 || deleted != null && deleted > 0) {
            return;
        }

        throw new VersionConflictException("Delete of %s expected version %s".formatted(path, version));
    }

    private void append(final String[] arguments, final StringBuilder payload, final Change change, final int offset) {
        final String value = this.encoded(change);

        arguments[offset] = change.getColumn();
        arguments[offset + 1] = value == null ? "" : value;

        if (!payload.isEmpty()) {
            payload.append('\n');
        }

        publish(payload, change, value);
    }

    private String encoded(final Change change) {
        if (change.getValue() instanceof final Decrement decrement) {
            return decrement.getDelta() + ":" + decrement.getFloor();
        }

        if (change.getType() == ChangeType.INCREMENT) {
            return String.valueOf(change.getValue());
        }

        return this.value(change);
    }

    private static String marker(final Change change) {
        if (change.getType() == ChangeType.DECREMENT_IF) {
            return DECREMENT;
        }

        if (change.getType() == ChangeType.INCREMENT) {
            return INCREMENT;
        }

        return change.getValue() == null ? UNSET : SET;
    }

    private String value(final Change change) {
        if (change.getValue() == null) {
            return null;
        }

        final Property<?, ?> property = this.property(change.getColumn());

        return property == null ? String.valueOf(change.getValue()) : encode(property, change.getValue());
    }

    private Property<?, ?> property(final String column) {
        return this.columnMap.get(column);
    }

    private static Long counter(final List<Object> result) {
        final Object counter = result.get(1);

        if (counter instanceof final Long value) {
            return value;
        }

        final String text = String.valueOf(counter);

        return text.isEmpty() ? null : Long.valueOf(text);
    }

    private static void publish(final StringBuilder payload, final Change change, final String value) {
        payload.append(change.getColumn()).append('\t').append(eventType(change)).append('\t').append(eventValue(change, value));
    }

    private static String eventType(final Change change) {
        return change.getValue() instanceof Decrement ? ChangeType.INCREMENT.name() : change.getType().name();
    }

    private static String eventValue(final Change change, final String value) {
        return RedisEvents.encodeValue(change.getValue() instanceof final Decrement decrement ? Long.toString(-decrement.getDelta()) : value);
    }

    private static <Owner, Value> String encode(final Property<Owner, Value> property, final Object value) {
        return ValueCodec.encode(property, property.getType().cast(value));
    }
}