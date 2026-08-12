package com.contest.leaderboard.domain;

import java.time.Duration;
import java.time.Instant;

/**
 * A clock that cannot step backwards.
 *
 * <p>Ranking, the submission cutoff and every contest phase transition read
 * their time from here. Reading them from {@code Instant.now()} would let an
 * NTP correction reorder two equal scores, or move a contest boundary under
 * requests already in flight (ARCHITECTURE-REVIEW.md F11).
 *
 * <p>The wall clock is sampled exactly once, at construction, and every later
 * reading is that anchor advanced by elapsed {@link System#nanoTime()} — which
 * is monotonic by specification. The cost is that this clock drifts from true
 * wall time at the rate of the host's oscillator error; {@link #driftFromWallClock()}
 * exposes that drift so it can be alarmed on rather than discovered.
 */
public final class MonotonicClock {

    private final Instant wallAnchor;
    private final long nanoAnchor;

    public MonotonicClock() {
        this(Instant.now(), System.nanoTime());
    }

    MonotonicClock(Instant wallAnchor, long nanoAnchor) {
        this.wallAnchor = wallAnchor;
        this.nanoAnchor = nanoAnchor;
    }

    public Instant now() {
        return wallAnchor.plusNanos(System.nanoTime() - nanoAnchor);
    }

    /** Positive when this clock runs ahead of the system wall clock. */
    public Duration driftFromWallClock() {
        return Duration.between(Instant.now(), now());
    }
}
