package me.trae.foundation.database.batch.record;

import lombok.experimental.UtilityClass;
import me.trae.foundation.database.api.write.Write;
import me.trae.foundation.database.api.write.change.Change;
import me.trae.foundation.database.api.write.change.Decrement;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.stream.Collectors;

@UtilityClass
public final class WriteRecord {

    public String line(final Write write) {
        return "%s\t%s\t%s\t%s\t%s\t%s".formatted(encode(write.getKey().getTable()), encode(write.getKey().getTenant()), write.getKey().getId(), write.getKind(), write.getExpectedVersion(), write.getChanges().stream()
                .map(WriteRecord::field)
                .collect(Collectors.joining(";")));
    }

    private String field(final Change change) {
        return "%s:%s:%s".formatted(encode(change.getColumn()), change.getType(), value(change.getValue()));
    }

    private String value(final Object value) {
        if (value == null) {
            return "n:";
        }

        if (value instanceof final Decrement decrement) {
            return "g:" + encode(decrement.getDelta() + "/" + decrement.getFloor());
        }

        if (value instanceof final byte[] bytes) {
            return "b:" + Base64.getEncoder().encodeToString(bytes);
        }

        if (value instanceof final Enum<?> constant) {
            return "e:" + encode(constant.getDeclaringClass().getName()) + ":" + encode(constant.name());
        }

        return "v:" + encode(value.getClass().getName()) + ":" + encode(String.valueOf(value));
    }

    private String encode(final String value) {
        if (value == null) {
            return "n";
        }

        return Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }
}