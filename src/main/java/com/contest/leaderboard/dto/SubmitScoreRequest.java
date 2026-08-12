package com.contest.leaderboard.dto;

import java.time.Instant;

/**
 * {@code submittedAt} is an accepted alias for {@code attemptTime}: the brief's
 * signature is {@code submitScore(contestId, userId, score, submittedAt)}, but that
 * argument is the client's claim about when the attempt happened, which this system
 * calls attemptTime and clamps rather than trusts. Both names are read so a client
 * written against the brief keeps working; attemptTime wins when a caller sends both.
 */
public record SubmitScoreRequest(
        String userId,
        Integer score,
        Instant attemptTime,
        Instant submittedAt) {

    public Instant effectiveAttemptTime() {
        return attemptTime != null ? attemptTime : submittedAt;
    }
}
