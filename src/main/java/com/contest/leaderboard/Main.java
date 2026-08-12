package com.contest.leaderboard;

import com.contest.leaderboard.config.Config;
import com.contest.leaderboard.controller.HttpApi;
import com.contest.leaderboard.controller.LeaderboardController;
import com.contest.leaderboard.repository.ContestRepository;
import com.contest.leaderboard.repository.Database;
import com.contest.leaderboard.repository.EntryRepository;
import com.contest.leaderboard.service.ContestLifecycleScheduler;
import com.contest.leaderboard.service.ContestRuntimeRegistry;
import com.contest.leaderboard.service.DemoDataSeeder;
import com.contest.leaderboard.service.LeaderboardService;
import com.contest.leaderboard.service.SubmissionGate;
import com.contest.leaderboard.service.TopNCache;
import com.contest.leaderboard.util.MonotonicClock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;

/**
 * Process entry point: one JVM, wired by hand in dependency order.
 *
 * <p>There is no DI container on purpose — the graph is a dozen objects deep and the construction
 * order is itself a correctness statement. Migrations run before any repository is handed out, and
 * the lifecycle scheduler starts before the socket opens so that the crash-recovery sweep
 * (ARCHITECTURE-REVIEW F3) has re-finalised any contest stranded by a previous death before the
 * first client can read a leaderboard that would otherwise still claim to be live.
 */
public final class Main {

    private static final Logger LOG = LoggerFactory.getLogger(Main.class);

    private Main() {
    }

    public static void main(String[] args) throws InterruptedException {
        var config = Config.fromEnv();
        var clock = new MonotonicClock();
        var db = new Database(config);

        ContestLifecycleScheduler scheduler = null;
        HttpApi api = null;
        try {
            db.migrate();

            var contests = new ContestRepository(db);
            var entries = new EntryRepository(db);
            var gate = new SubmissionGate(clock);
            // The registry rebuilds a contest's Fenwick index from contest_entry on first touch,
            // which is what makes the in-heap exact rank survive a restart without a rank cache.
            var runtimes = new ContestRuntimeRegistry(entries::loadInto);
            var topNCache = new TopNCache(clock,
                    Duration.ofSeconds(config.topNCacheTtlSeconds()),
                    config.maxLeaderboardLimit());

            var service = new LeaderboardService(contests, entries, runtimes, gate, topNCache, clock, config);

            // Before the port opens, so the first request already sees a full board rather
            // than an empty one. A no-op when the contest already has entries, which is
            // what makes a restart cheap.
            new DemoDataSeeder(contests, entries, runtimes, clock, config).seedIfAbsent();

            scheduler = new ContestLifecycleScheduler(service, clock,
                    Duration.ofSeconds(config.lifecycleTickSeconds()));
            scheduler.start();

            api = new HttpApi(new LeaderboardController(service, clock, config), config);
            api.start();
        } catch (RuntimeException e) {
            LOG.error("startup failed", e);
            shutdown(scheduler, api, db);
            System.exit(1);
            return;
        }

        // The JDBC url can carry credentials as query parameters, so only the part before '?' is
        // ever logged; the password itself is never printed in any form.
        LOG.info("leaderboard listening on port {} against {} (clock drift {})",
                api.port(), safeJdbcUrl(config.jdbcUrl()), clock.driftFromWallClock());

        var stopped = new CountDownLatch(1);
        var finalScheduler = scheduler;
        var finalApi = api;
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            shutdown(finalScheduler, finalApi, db);
            stopped.countDown();
        }, "leaderboard-shutdown"));

        // The HttpServer's worker threads are virtual, and virtual threads never keep the JVM
        // alive, so main returning here would terminate the process immediately. Park until the
        // shutdown hook says the server is actually down.
        stopped.await();
    }

    /**
     * Reverse dependency order: stop generating work, then stop accepting it, then release the pool.
     *
     * <p>Closing the Database first would fail every in-flight submit transaction and every
     * lifecycle sweep already inside a FOR UPDATE, turning a clean stop into a burst of 503s.
     */
    private static void shutdown(ContestLifecycleScheduler scheduler, HttpApi api, Database db) {
        closeQuietly("lifecycle scheduler", scheduler);
        closeQuietly("http api", api);
        closeQuietly("database", db);
    }

    private static void closeQuietly(String what, AutoCloseable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
            LOG.info("closed {}", what);
        } catch (Exception e) {
            // One component refusing to die must not stop the next one from being closed.
            LOG.warn("failed to close {}", what, e);
        }
    }

    private static String safeJdbcUrl(String url) {
        var query = url.indexOf('?');
        return query < 0 ? url : url.substring(0, query);
    }
}
