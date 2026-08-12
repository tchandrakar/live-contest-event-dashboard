package com.contest.leaderboard.domain;

import java.time.Instant;
import java.util.Objects;

/**
 * A contest and its window.
 *
 * <p>{@code finalised} is the one piece of lifecycle state that is durable; every
 * other phase is a function of the clock, computed by {@link #phaseAt}.
 */
public record Contest(
        String contestId,
        String name,
        Instant startsAt,
        Instant endsAt,
        int graceWindowSeconds,
        boolean finalised,
        Instant finalisedAt) {

    public Contest {
        Objects.requireNonNull(contestId, "contestId");
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(startsAt, "startsAt");
        Objects.requireNonNull(endsAt, "endsAt");
        if (!endsAt.isAfter(startsAt)) {
            throw new IllegalArgumentException("endsAt must be after startsAt");
        }
        if (graceWindowSeconds < 0) {
            throw new IllegalArgumentException("graceWindowSeconds must not be negative");
        }
    }

    /** The last instant at which a submission may still arrive. */
    public Instant acceptingUntil() {
        return endsAt.plusSeconds(graceWindowSeconds);
    }

    public ContestPhase phaseAt(Instant now) {
        if (finalised) {
            return ContestPhase.FINAL;
        }
        if (now.isBefore(startsAt)) {
            return ContestPhase.SCHEDULED;
        }
        if (!now.isAfter(endsAt)) {
            return ContestPhase.RUNNING;
        }
        if (!now.isAfter(acceptingUntil())) {
            return ContestPhase.GRACE;
        }
        return ContestPhase.FINALISING;
    }

    /** True once the contest is past its grace window and owes a final result. */
    public boolean readyToFinalise(Instant now) {
        return !finalised && now.isAfter(acceptingUntil());
    }
}
