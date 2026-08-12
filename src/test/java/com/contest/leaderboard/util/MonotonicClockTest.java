package com.contest.leaderboard.util;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The whole point of this clock is that it cannot step backwards, because an NTP
 * correction that moved time back would reorder two equal scores or move a contest
 * boundary under requests already in flight (ARCHITECTURE-REVIEW.md F11). These
 * tests are in the same package so they can use the package-private anchor
 * constructor and prove the anchor, not the wall clock, governs every reading.
 */
class MonotonicClockTest {

    /** Long before any plausible system clock, so "the anchor won" is unambiguous. */
    private static final Instant ANCHOR = Instant.parse("2000-01-01T00:00:00Z");

    @Test
    @DisplayName("now() never steps back across many rapid calls")
    void nowNeverStepsBackAcrossRapidCalls() {
        var clock = new MonotonicClock();
        Instant previous = clock.now();
        for (int i = 0; i < 200_000; i++) {
            Instant current = clock.now();
            final Instant seen = previous;
            assertFalse(current.isBefore(seen),
                    () -> "clock stepped back: " + seen + " -> " + current);
            previous = current;
        }
        assertFalse(previous.isBefore(ANCHOR));
    }

    @Test
    @DisplayName("two readings differ by roughly the elapsed real time")
    void readingsAdvanceByRoughlyElapsedRealTime() throws InterruptedException {
        var clock = new MonotonicClock();

        long realBefore = System.nanoTime();
        Instant first = clock.now();
        Thread.sleep(50);
        Instant second = clock.now();
        long realAfter = System.nanoTime();

        Duration observed = Duration.between(first, second);
        long realElapsed = realAfter - realBefore;

        // The two readings bracket the sleep, so the clock's delta can never exceed
        // the real elapsed time measured around them, and must cover the sleep.
        assertFalse(observed.isNegative(), "readings went backwards: " + observed);
        assertTrue(observed.toNanos() <= realElapsed,
                () -> "clock ran fast: " + observed.toNanos() + "ns vs real " + realElapsed + "ns");
        assertTrue(observed.toMillis() >= 40,
                () -> "clock ran slow: " + observed.toMillis() + "ms over a 50ms sleep");
    }

    @Test
    @DisplayName("a fixed anchor makes now() advance from that anchor")
    void anchoredClockAdvancesFromItsAnchor() throws InterruptedException {
        long nanoAnchor = System.nanoTime();
        var clock = new MonotonicClock(ANCHOR, nanoAnchor);

        // Sandwich the reading between two nanoTime samples: the reading must sit
        // inside anchor+[before, after]. No tolerance constant, no flakiness.
        long before = System.nanoTime() - nanoAnchor;
        Instant reading = clock.now();
        long after = System.nanoTime() - nanoAnchor;

        assertFalse(reading.isBefore(ANCHOR.plusNanos(before)), "reading preceded the anchor window");
        assertFalse(reading.isAfter(ANCHOR.plusNanos(after)), "reading overshot the anchor window");

        Thread.sleep(20);
        Instant later = clock.now();
        assertTrue(later.isAfter(reading));
        assertTrue(Duration.between(ANCHOR, later).toMillis() >= 20,
                "the anchored clock did not advance from its anchor");
    }

    @Test
    @DisplayName("the anchor governs, not the system wall clock")
    void anchorGovernsNotTheWallClock() {
        var clock = new MonotonicClock(ANCHOR, System.nanoTime());
        Instant reading = clock.now();

        assertFalse(reading.isBefore(ANCHOR));
        // Still in the year 2000 territory: a fresh reading is seconds from the
        // anchor, not decades from it, so nothing re-samples Instant.now().
        assertTrue(Duration.between(ANCHOR, reading).toSeconds() < 60,
                () -> "reading drifted off the anchor: " + reading);
        assertTrue(reading.isBefore(Instant.now().minus(Duration.ofDays(365))));
    }

    @Test
    @DisplayName("a freshly constructed clock has negligible drift from the wall clock")
    void freshClockHasNegligibleDrift() {
        Duration drift = new MonotonicClock().driftFromWallClock();
        assertTrue(Math.abs(drift.toMillis()) < 1_000,
                () -> "unexpected drift at construction: " + drift);
    }

    @Test
    @DisplayName("driftFromWallClock reports how far the anchor sits from wall time")
    void anchoredClockReportsItsDrift() {
        // Negative: this clock runs far behind the system wall clock by construction.
        Duration drift = new MonotonicClock(ANCHOR, System.nanoTime()).driftFromWallClock();
        assertTrue(drift.isNegative(), () -> "expected a negative drift, got " + drift);
        assertTrue(drift.abs().toDays() > 365, () -> "drift understated: " + drift);
    }

    @Test
    @DisplayName("readings stay non-decreasing under concurrent readers")
    void monotonicUnderConcurrentReaders() throws Exception {
        var clock = new MonotonicClock();
        Instant floor = clock.now();

        int threads = 4;
        var startGate = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(threads);
        var lastReadings = new ArrayList<Future<Instant>>();
        try {
            for (int t = 0; t < threads; t++) {
                lastReadings.add(pool.submit(() -> {
                    startGate.await();
                    Instant previous = clock.now();
                    for (int i = 0; i < 20_000; i++) {
                        Instant current = clock.now();
                        if (current.isBefore(previous)) {
                            throw new AssertionError("clock stepped back: " + previous + " -> " + current);
                        }
                        previous = current;
                    }
                    return previous;
                }));
            }
            startGate.countDown();
            pool.shutdown();
            assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS), "readers did not finish");
        } finally {
            pool.shutdownNow();
        }

        Instant ceiling = clock.now();
        for (var reading : lastReadings) {
            Instant last = reading.get();
            assertFalse(last.isBefore(floor), "a reader saw a time before the test started");
            assertFalse(last.isAfter(ceiling), "a reader saw a time after the test ended");
        }
    }
}
