package com.contest.leaderboard.dto;

import com.contest.leaderboard.model.RankedEntry;

import java.time.Instant;
import java.util.List;

/**
 * The player's own standing plus the slice of the board centred on them. Rank 47,231 out
 * of 100,000 is a number nobody can read anything into; the players immediately ahead and
 * behind, and the score gap to each, turn it into something actionable — how close the
 * next place is, and how much cushion there is below.
 * <p>
 * {@code entries} carries the surrounding players in board order and includes the player
 * themselves, so a client can highlight the row matching {@code userId} rather than
 * splicing them in. Near the top or bottom of the board the slice is simply shorter on
 * that side. {@code outOf} counts players who have submitted, matching MyRankResponse.
 */
public record NeighbourhoodResponse(
        String contestId,
        String phase,
        Instant computedAt,
        String userId,
        int rank,
        int score,
        int outOf,
        List<RankedEntry> entries) {
}
