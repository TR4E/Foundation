package me.trae.foundation.database.postgres.driver;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import me.trae.foundation.database.api.driver.Driver;
import me.trae.foundation.database.postgres.PostgresSettings;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.conf.Settings;
import org.jooq.impl.DSL;
import org.postgresql.ds.PGSimpleDataSource;

import java.sql.Connection;

@RequiredArgsConstructor
public final class PostgresDriver implements Driver {

    @Getter
    private final PostgresSettings settings;

    private HikariDataSource dataSource;

    private volatile DSLContext context;

    private boolean closed;

    @Override
    public synchronized void open() {
        if (this.closed) {
            throw new IllegalStateException("Postgres driver has been closed");
        }

        if (this.dataSource != null) {
            return;
        }

        try {
            this.dataSource = new HikariDataSource(this.createConfig());

            this.context = DSL.using(this.dataSource, SQLDialect.POSTGRES, new Settings().withExecuteLogging(false).withQueryTimeout(Math.toIntExact(Math.ceilDiv(this.settings.getTimeout(), 1000L))));
        } catch (final RuntimeException exception) {
            if (this.dataSource != null) {
                try {
                    this.dataSource.close();
                } catch (final RuntimeException suppressed) {
                    exception.addSuppressed(suppressed);
                }

                this.dataSource = null;
            }

            throw exception;
        }
    }

    @Override
    public synchronized void close() {
        if (this.closed) {
            return;
        }

        this.closed = true;

        this.context = null;

        if (this.dataSource != null) {
            try {
                this.dataSource.close();
            } finally {
                this.dataSource = null;
            }
        }
    }

    public void evictConnection(final Connection connection) {
        final HikariDataSource dataSource = this.dataSource;
        if (dataSource == null) {
            return;
        }

        dataSource.evictConnection(connection);
    }

    public DSLContext getContext() {
        final DSLContext context = this.context;
        if (context == null) {
            throw new IllegalStateException("Postgres driver is not open");
        }

        return context;
    }

    private HikariConfig createConfig() {
        final PGSimpleDataSource dataSource = new PGSimpleDataSource();

        dataSource.setServerNames(new String[]{this.settings.getHost()});
        dataSource.setPortNumbers(new int[]{this.settings.getPort()});
        dataSource.setDatabaseName(this.settings.getDatabaseName());

        final HikariConfig config = new HikariConfig();

        config.setDataSource(dataSource);

        config.setUsername(this.settings.getUsername());
        config.setPassword(this.settings.getPassword());

        config.setMaximumPoolSize(this.settings.getMaximumPoolSize());
        config.setConnectionTimeout(this.settings.getTimeout());

        return config;
    }
}