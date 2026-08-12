package com.contest.leaderboard.dto;

import com.contest.leaderboard.model.RankedEntry;

import java.time.Instant;
import java.util.List;

/**
 * {@code computedAt} is returned so a caller can show how fresh the board is rather
 * than presenting it as live. While a contest runs the entries come from a cache with
 * a few seconds of TTL; once it is FINAL they are the stored standings and cannot change.
 */
public record LeaderboardResponse(
        String contestId,
        String phase,
        Instant computedAt,
        int submitterCount,
        List<RankedEntry> entries) {
}
