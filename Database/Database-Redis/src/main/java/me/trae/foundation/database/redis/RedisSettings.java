package me.trae.foundation.database.redis;

public interface RedisSettings {

    String getHost();

    int getPort();

    String getUsername();

    String getPassword();

    int getDatabase();

    long getTimeout();
}