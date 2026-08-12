package com.contest.leaderboard.service;

import com.contest.leaderboard.util.MonotonicClock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Clock-driven contest transitions.
 *
 * <p>ARCHITECTURE-REVIEW F3: the original container diagram had no component that owned
 * time-triggered state changes - finalisation was implicitly piggybacked on request traffic.
 * A contest whose last submission arrives before endsAt would therefore sit in phase='OPEN'
 * forever, never publishing contest_result, because nothing would ever ask it to. This is the
 * component that owns that transition, and it is also the crash-recovery path: the very first
 * tick fired by {@link #start()} is the startup sweep that re-runs any finalisation lost to a
 * process death mid-transaction.
 */
public final class ContestLifecycleScheduler implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(ContestLifecycleScheduler.class);

    private final LeaderboardService service;
    private final MonotonicClock clock;
    private final Duration tickInterval;
    private final ScheduledExecutorService executor;
    private final AtomicBoolean started = new AtomicBoolean();

    public ContestLifecycleScheduler(LeaderboardService service, MonotonicClock clock, Duration tickInterval) {
        this.service = service;
        this.clock = clock;
        this.tickInterval = tickInterval;
        // Daemon so a forgotten close() can never hold the JVM open; single thread so two ticks
        // never overlap and race each other for the same FOR UPDATE lock.
        ThreadFactory factory = r -> {
            var t = new Thread(r, "contest-lifecycle");
            t.setDaemon(true);
            return t;
        };
        this.executor = Executors.newSingleThreadScheduledExecutor(factory);
    }

    public void start() {
        if (!started.compareAndSet(false, true)) {
            return;
        }
        // Run the recovery sweep inline on the caller's thread so startup is not "ready" until
        // stranded contests have been dealt with, then schedule the steady-state ticks.
        runOnce();
        // Fixed *delay*, not fixed rate: a slow sweep must not queue up a burst of catch-up runs.
        long millis = Math.max(1L, tickInterval.toMillis());
        executor.scheduleWithFixedDelay(this::runOnce, millis, millis, TimeUnit.MILLISECONDS);
    }

    /**
     * One sweep. Returns the number of contests finalised.
     *
     * <p>Nothing may escape: scheduleWithFixedDelay silently cancels a task whose run throws, so a
     * single transient SQLException would stop every future contest from ever finalising - with no
     * error after the first. Swallowing here is what keeps the timer alive.
     */
    public int runOnce() {
        try {
            int finalised = service.recoverPendingFinalisations();
            if (finalised > 0) {
                LOG.info("lifecycle tick finalised {} contest(s) at {}", finalised, clock.now());
            }
            return finalised;
        } catch (RuntimeException e) {
            LOG.error("lifecycle tick failed; will retry on the next tick", e);
            return 0;
        }
    }

    @Override
    public void close() {
        executor.shutdownNow();
        try {
            if (!executor.awaitTermination(2, TimeUnit.SECONDS)) {
                LOG.warn("lifecycle executor did not terminate within 2s");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
