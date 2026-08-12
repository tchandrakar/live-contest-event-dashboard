package com.contest.leaderboard.model;

/**
 * One row of a leaderboard: who, what they scored, and where that puts them.
 *
 * <p>Rank is 1-based and is always <em>over submitters</em> — a player who has
 * never submitted has no row here at all rather than a rank at the bottom (F6).
 */
public record RankedEntry(String userId, int score, int rank) {
}
