package me.trae.foundation.database.postgres;

public interface PostgresSettings {

    String getHost();

    int getPort();

    String getUsername();

    String getPassword();

    String getDatabaseName();

    int getMaximumPoolSize();

    long getTimeout();
}