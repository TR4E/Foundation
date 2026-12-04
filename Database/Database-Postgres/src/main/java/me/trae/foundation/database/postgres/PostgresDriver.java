package me.trae.foundation.database.postgres;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import lombok.RequiredArgsConstructor;
import me.trae.foundation.database.api.driver.Driver;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.conf.Settings;
import org.jooq.impl.DSL;

@RequiredArgsConstructor
public final class PostgresDriver implements Driver {

    private final HikariConfig config;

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
            this.dataSource = new HikariDataSource(this.config);

            this.context = DSL.using(this.dataSource, SQLDialect.POSTGRES, new Settings().withExecuteLogging(false).withQueryTimeout(10));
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

    public DSLContext getContext() {
        final DSLContext context = this.context;
        if (context == null) {
            throw new IllegalStateException("Postgres driver is not open");
        }

        return context;
    }
}