package com.contest.leaderboard.dto;

import com.contest.leaderboard.model.RankedEntry;

import java.time.Instant;
import java.util.List;

/**
 * {@code computedAt} is returned so a caller can show how fresh the board is rather
 * than presenting it as live. While a contest runs the entries come from a cache with
 * a few seconds of TTL; once it is FINAL they are the stored standings and cannot change.
 * <p>
 * {@code offset} and {@code limit} echo back the window actually served, which is not
 * always the window asked for — {@code limit} is clamped to the configured maximum — so a
 * client paginates from what it got, not from what it requested. {@code hasMore} says
 * whether anything follows this window, which is what a "next page" control needs; it is
 * cheaper and more honest than a total, since the live board shifts between requests.
 */
public record LeaderboardResponse(
        String contestId,
        String phase,
        Instant computedAt,
        int submitterCount,
        int offset,
        int limit,
        boolean hasMore,
        List<RankedEntry> entries) {
}
