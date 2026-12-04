package me.trae.foundation.database.redis.codec;

import com.esotericsoftware.kryo.Kryo;
import com.esotericsoftware.kryo.Serializer;
import com.esotericsoftware.kryo.io.Input;
import com.esotericsoftware.kryo.io.Output;
import com.esotericsoftware.kryo.util.Pool;
import lombok.experimental.UtilityClass;

import java.util.UUID;

@UtilityClass
public final class RedisCodec {

    private final Pool<Kryo> KRYO_POOL = new Pool<>(true, false, 128) {

        @Override
        protected Kryo create() {
            final Kryo kryo = new Kryo();

            kryo.setRegistrationRequired(false);
            kryo.setReferences(true);
            kryo.setClassLoader(RedisCodec.class.getClassLoader());

            kryo.addDefaultSerializer(UUID.class, new Serializer<UUID>() {

                @Override
                public void write(final Kryo kryo, final Output output, final UUID value) {
                    output.writeLong(value.getMostSignificantBits());
                    output.writeLong(value.getLeastSignificantBits());
                }

                @Override
                public UUID read(final Kryo kryo, final Input input, final Class<? extends UUID> type) {
                    return new UUID(input.readLong(), input.readLong());
                }
            });

            return kryo;
        }
    };

    private final Pool<Output> OUTPUT_POOL = new Pool<>(true, false, 128) {

        @Override
        protected Output create() {
            return new Output(512, -1);
        }
    };

    private final Pool<Input> INPUT_POOL = new Pool<>(true, false, 128) {

        @Override
        protected Input create() {
            return new Input();
        }
    };

    public byte[] encode(final Object value) {
        final Kryo kryo = KRYO_POOL.obtain();

        final Output output = OUTPUT_POOL.obtain();

        try {
            output.reset();

            kryo.writeClassAndObject(output, value);

            return output.toBytes();
        } finally {
            kryo.reset();

            output.reset();

            KRYO_POOL.free(kryo);

            if (output.getBuffer().length <= 65_536) {
                OUTPUT_POOL.free(output);
            }
        }
    }

    @SuppressWarnings("unchecked")
    public <Value> Value decode(final byte[] bytes) {
        final Kryo kryo = KRYO_POOL.obtain();

        final Input input = INPUT_POOL.obtain();

        try {
            input.setBuffer(bytes);

            return (Value) kryo.readClassAndObject(input);
        } finally {
            kryo.reset();

            input.setBuffer(new byte[0]);

            KRYO_POOL.free(kryo);

            INPUT_POOL.free(input);
        }
    }
}