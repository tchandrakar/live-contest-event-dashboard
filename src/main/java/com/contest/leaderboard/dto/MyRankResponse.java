package com.contest.leaderboard.dto;

/**
 * {@code outOf} is the number of players who have <em>submitted</em>, not the number
 * registered for the contest. A player who has never submitted has no rank at all and
 * gets a 404 instead of this response.
 */
public record MyRankResponse(
        String userId,
        int score,
        int rank,
        int outOf,
        String phase) {
}
