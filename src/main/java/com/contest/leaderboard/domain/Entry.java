package com.contest.leaderboard.domain;

import java.time.Instant;

/**
 * A player's best attempt in one contest. There is exactly one of these per
 * player per contest — beaten attempts are overwritten, never kept.
 *
 * @param seq          server-assigned, strictly increasing within a contest.
 *                     This, not {@code submittedAt}, is the tie-break key.
 * @param submittedAt  when the server admitted the request. Stored for display
 *                     and audit; never compared.
 * @param attemptTime  when the player says the attempt was made, already clamped
 *                     to at most {@code submittedAt}. Decides eligibility only.
 */
public record Entry(
        String contestId,
        String userId,
        int score,
        long seq,
        Instant submittedAt,
        Instant attemptTime) {

    public static final int MIN_SCORE = 0;
    public static final int MAX_SCORE = 1_000_000;
}
