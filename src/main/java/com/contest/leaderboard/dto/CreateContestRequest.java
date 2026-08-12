package com.contest.leaderboard.dto;

import java.time.Instant;

/**
 * {@code startsAt} may be omitted, meaning "start now". {@code graceWindowSeconds}
 * may be omitted, defaulting to 5 seconds.
 */
public record CreateContestRequest(
        String contestId,
        String name,
        Instant startsAt,
        Instant endsAt,
        Integer graceWindowSeconds) {
}
