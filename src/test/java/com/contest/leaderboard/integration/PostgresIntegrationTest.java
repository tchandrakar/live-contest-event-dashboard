package com.contest.leaderboard.integration;

import com.contest.leaderboard.config.Config;
import com.contest.leaderboard.repository.ContestRepository;
import com.contest.leaderboard.repository.Database;
import com.contest.leaderboard.repository.EntryRepository;
import com.contest.leaderboard.service.ContestRuntimeRegistry;
import com.contest.leaderboard.service.LeaderboardService;
import com.contest.leaderboard.service.SubmissionGate;
import com.contest.leaderboard.service.TopNCache;
import com.contest.leaderboard.util.MonotonicClock;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;

/**
 * Base class for tests that need a real Postgres.
 *
 * <p>Several of this system's guarantees are database facts rather than Java facts and
 * cannot be tested against a mock: the best-score merge is atomic because
 * {@code ON CONFLICT DO UPDATE ... WHERE} takes a row lock, and the contest freeze is a
 * {@code FOR SHARE} / {@code FOR UPDATE} barrier on the contest row. A fake repository
 * would assert nothing about either. So these tests run against the same engine
 * production uses, in a throwaway container.
 *
 * <p>The container is started once for the whole suite and shared by every subclass —
 * starting a fresh Postgres per test class would dominate the runtime. Isolation comes
 * from {@link #resetTables()} between tests instead, plus per-test contest ids.
 */
@Testcontainers
abstract class PostgresIntegrationTest {

    // Deliberately not annotated @Container: that would tie the lifecycle to one
    // subclass. Started once here and reused across every integration test.
    private static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>("postgres:16-alpine")
                    .withDatabaseName("leaderboard")
                    .withUsername("leaderboard")
                    .withPassword("leaderboard");

    protected static Database db;
    protected static Config config;

    protected ContestRepository contests;
    protected EntryRepository entries;
    protected ContestRuntimeRegistry runtimes;
    protected TopNCache topNCache;
    protected SubmissionGate gate;
    protected LeaderboardService service;
    protected MonotonicClock clock;

    @BeforeAll
    static void startDatabase() {
        if (!POSTGRES.isRunning()) {
            POSTGRES.start();
        }
        if (db == null) {
            config = new Config(
                    POSTGRES.getJdbcUrl(),
                    POSTGRES.getUsername(),
                    POSTGRES.getPassword(),
                    8,      // poolSize — enough for the concurrency tests to actually overlap
                    0,      // httpPort — no HTTP server in these tests
                    5,      // topNCacheTtlSeconds
                    100,    // maxLeaderboardLimit
                    1);     // lifecycleTickSeconds
            db = new Database(config);
            db.migrate();
        }
    }

    @AfterAll
    static void ensureContainerOutlivesSubclass() {
        // Intentionally empty. The container and pool are shared across subclasses, so
        // neither is closed here; the JVM exiting at the end of the suite reclaims both.
    }

    @BeforeEach
    void wireFreshCollaborators() {
        resetTables();

        clock = new MonotonicClock();
        contests = new ContestRepository(db);
        entries = new EntryRepository(db);
        // A fresh registry per test: the rank index is in-heap derived state, and
        // rebuilding it from an empty database is exactly what a restart would do.
        runtimes = new ContestRuntimeRegistry(entries::loadInto);
        topNCache = new TopNCache(clock, Duration.ofSeconds(config.topNCacheTtlSeconds()),
                config.maxLeaderboardLimit());
        gate = new SubmissionGate(clock);
        service = new LeaderboardService(db, contests, entries, runtimes, gate, topNCache,
                clock, config);
    }

    /**
     * Truncate rather than drop and re-migrate: it is far faster, and CASCADE handles
     * the foreign keys from contest_entry and contest_result back to contest.
     */
    protected void resetTables() {
        db.withConnection(connection -> {
            try (var statement = connection.createStatement()) {
                statement.execute(
                        "TRUNCATE contest_result, contest_entry, contest RESTART IDENTITY CASCADE");
            }
            return null;
        });
    }

    /** Runs a statement against the test database, for assertions that read raw rows. */
    protected int executeUpdate(String sql, Object... params) {
        return db.withConnection(connection -> {
            try (var statement = connection.prepareStatement(sql)) {
                for (int i = 0; i < params.length; i++) {
                    statement.setObject(i + 1, params[i]);
                }
                return statement.executeUpdate();
            }
        });
    }
}
