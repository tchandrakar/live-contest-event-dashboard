package com.contest.leaderboard.dto;

import java.time.Instant;

/**
 * {@code phase} is the derived lifecycle state at the moment of the request —
 * SCHEDULED, RUNNING, GRACE, FINALISING or FINAL — not the two-valued phase the
 * database stores.
 */
public record ContestResponse(
        String contestId,
        String name,
        Instant startsAt,
        Instant endsAt,
        int graceWindowSeconds,
        String phase,
        int submitterCount) {
}
