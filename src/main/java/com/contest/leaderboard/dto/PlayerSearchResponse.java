package com.contest.leaderboard.dto;

import com.contest.leaderboard.model.RankedEntry;

import java.util.List;

/**
 * {@code matches} is the size of {@code entries} — how many players were returned, not how
 * many exist. The search is capped at a limit, so a prefix hit by thousands of players
 * still comes back with at most that many; reporting the cap as a total would tell the
 * caller there are 20 matching players when there are 4,000. A client that wants to say
 * "showing the first N" can compare {@code matches} against the limit it asked for.
 */
public record PlayerSearchResponse(
        String contestId,
        String phase,
        String query,
        int matches,
        List<RankedEntry> entries) {
}
