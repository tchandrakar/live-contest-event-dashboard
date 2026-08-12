package com.contest.leaderboard.repository;

import com.contest.leaderboard.config.Config;
import com.contest.leaderboard.exception.LeaderboardException;
import com.contest.leaderboard.exception.RejectionReason;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.flywaydb.core.Flyway;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import javax.sql.DataSource;

/**
 * The pool, the migrations, and the two ways to run SQL.
 *
 * <p>Everything that touches Postgres goes through {@link #inTransaction} or
 * {@link #withConnection}, so connection lifecycle, rollback and the SQLException
 * to {@link LeaderboardException} translation exist in exactly one place. No
 * repository borrows a connection itself.
 */
public final class Database implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(Database.class);

    /**
     * Under the 1 s submit SLA, not over it (ARCHITECTURE-REVIEW.md F9: the
     * original design put a 2 s statement timeout inside a 1 s SLA, so the
     * failure path breached the SLA by construction — the request could only
     * report the timeout at ~2.1 s). 700 ms leaves room for connection
     * acquisition, HTTP and serialisation inside the same second.
     */
    private static final int STATEMENT_TIMEOUT_MILLIS = 700;

    /**
     * How long a caller waits for a free connection. Same budget logic: a borrow
     * that queues behind the SLA is a breach whatever the statement then does, so
     * exhaustion surfaces fast as STORE_UNAVAILABLE rather than parking the
     * caller for Hikari's 30 s default.
     */
    private static final long CONNECTION_TIMEOUT_MILLIS = 500;

    /**
     * Startup is the one place a slow first connection is worth waiting out —
     * against a container that is still booting, failing in 500 ms would just be
     * a race. This window governs pool initialisation only, not borrows.
     */
    private static final long INITIALISATION_TIMEOUT_MILLIS = 10_000;

    private final HikariDataSource dataSource;

    public Database(Config config) {
        var hikari = new HikariConfig();
        hikari.setJdbcUrl(config.jdbcUrl());
        hikari.setUsername(config.dbUser());
        hikari.setPassword(config.dbPassword());
        hikari.setMaximumPoolSize(config.poolSize());
        hikari.setConnectionTimeout(CONNECTION_TIMEOUT_MILLIS);
        hikari.setInitializationFailTimeout(INITIALISATION_TIMEOUT_MILLIS);
        hikari.setPoolName("leaderboard-pool");
        // Reads run on the connection as-is; only inTransaction turns it off, and
        // it restores this before handing the connection back.
        hikari.setAutoCommit(true);
        this.dataSource = new HikariDataSource(hikari);
    }

    /** Fails loudly: a process that starts on an unmigrated schema is worse than one that does not start. */
    public void migrate() {
        Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                // No baselining: an existing non-empty schema without a Flyway
                // history is a surprise we want to hear about, not paper over.
                .baselineOnMigrate(false)
                .load()
                .migrate();
    }

    public DataSource dataSource() {
        return dataSource;
    }

    public interface SqlWork<T> {
        T apply(Connection c) throws SQLException;
    }

    /**
     * Runs {@code work} in one transaction, capped at {@link #STATEMENT_TIMEOUT_MILLIS}.
     *
     * <p>A {@link LeaderboardException} thrown by the work itself — the write path
     * rejecting a closed or missing contest after the row lock — rolls the
     * transaction back and propagates with its own reason intact. Only real
     * SQLExceptions become STORE_UNAVAILABLE.
     */
    public <T> T inTransaction(SqlWork<T> work) {
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            try {
                applyStatementTimeout(c);
                T result = work.apply(c);
                c.commit();
                return result;
            } catch (Throwable t) {
                // Throwable, not just SQLException|RuntimeException: restoring
                // autoCommit below *commits* any transaction still open (JDBC
                // spec), so every abnormal exit must roll back first or a
                // half-finished write would be made durable on the way out.
                // Precise rethrow keeps the declared type as SQLException.
                rollbackQuietly(c);
                throw t;
            } finally {
                restoreAutoCommitQuietly(c);
            }
        } catch (SQLException e) {
            throw new LeaderboardException(RejectionReason.STORE_UNAVAILABLE,
                    "database transaction failed: " + e.getMessage(), e);
        }
    }

    /** For single statements that need no transaction — reads, and the index rebuild. */
    public <T> T withConnection(SqlWork<T> work) {
        // Deliberately no statement timeout here: SET LOCAL is scoped to a
        // transaction block, and outside one Postgres logs a warning and ignores
        // it. Setting a session-level timeout instead would outlive this borrow
        // and silently apply to whoever gets the connection next.
        try (Connection c = dataSource.getConnection()) {
            return work.apply(c);
        } catch (SQLException e) {
            throw new LeaderboardException(RejectionReason.STORE_UNAVAILABLE,
                    "database query failed: " + e.getMessage(), e);
        }
    }

    @Override
    public void close() {
        dataSource.close();
    }

    private static void applyStatementTimeout(Connection c) throws SQLException {
        try (Statement s = c.createStatement()) {
            // LOCAL, so it dies with the transaction and cannot leak into the next
            // borrower of this pooled connection. The value is an int constant, so
            // there is nothing here to parameterise.
            s.execute("SET LOCAL statement_timeout = " + STATEMENT_TIMEOUT_MILLIS);
        }
    }

    private static void rollbackQuietly(Connection c) {
        try {
            c.rollback();
        } catch (SQLException e) {
            // The original failure is the one worth reporting; a rollback that
            // also fails means the connection is gone and Hikari will evict it.
            LOG.warn("rollback failed, discarding connection", e);
        }
    }

    private static void restoreAutoCommitQuietly(Connection c) {
        try {
            c.setAutoCommit(true);
        } catch (SQLException e) {
            LOG.warn("could not restore autoCommit before returning connection", e);
        }
    }
}
