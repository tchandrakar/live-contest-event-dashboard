package com.contest.leaderboard.model;

import java.util.List;

/**
 * A window onto an ordered board: the rows themselves plus enough context to place them.
 *
 * <p>{@code total} and {@code hasMore} are carried rather than left to the caller because
 * neither is inferable from a page alone. A client rendering "1-25 of 100,000" would
 * otherwise need a second call just to count, and a short page is ambiguous — fewer rows
 * than {@code limit} can mean the end of the board, or a limit that was clamped on the way in.
 * Deciding whether to draw a Next button should never be a guess.
 */
public record LeaderboardPage(List<RankedEntry> entries, int offset, int limit, int total, boolean hasMore) {

    public LeaderboardPage {
        entries = List.copyOf(entries);
    }

    public static LeaderboardPage of(List<RankedEntry> entries, int offset, int limit, int total) {
        return new LeaderboardPage(entries, offset, limit, total, offset + entries.size() < total);
    }
}
