package me.trae.foundation.database.redis;

import lombok.AllArgsConstructor;
import lombok.Getter;
import me.trae.foundation.database.redis.driver.RedisDriver;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

final class RedisTestEnvironment {

    static RedisDriver createDriver() {
        final String port = System.getenv("FOUNDATION_TEST_REDIS_PORT");

        assumeTrue(port != null, "Set FOUNDATION_TEST_REDIS_PORT to a disposable Redis instance");

        return new RedisDriver(new Settings("127.0.0.1", Integer.parseInt(port), System.getenv("FOUNDATION_TEST_REDIS_USERNAME"), System.getenv("FOUNDATION_TEST_REDIS_PASSWORD"), 0, 3_000L));
    }

    @AllArgsConstructor
    @Getter
    private static final class Settings implements RedisSettings {

        private final String host;
        private final int port;
        private final String username, password;
        private final int database;
        private final long timeout;
    }
}