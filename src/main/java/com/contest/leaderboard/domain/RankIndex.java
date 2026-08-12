package com.contest.leaderboard.domain;

import java.util.HashMap;
import java.util.Map;
import java.util.NavigableSet;
import java.util.OptionalInt;
import java.util.TreeSet;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Exact, live rank for one contest, held in heap.
 *
 * <p>This replaces both the count-on-read query and the rank cache the original
 * design carried. Requirement N8 states that score is a bounded integer, so rank
 * is a prefix-sum over a fixed domain rather than a scan over players: a Fenwick
 * tree answers "how many players scored above me" in O(log S) — about 20 array
 * operations — instead of range-scanning up to 100,000 index entries per read
 * (ARCHITECTURE-REVIEW.md F2). Because the answer is exact and always current,
 * there is nothing left to cache and therefore no staleness, no duplicate ranks
 * and no cache-eviction story (F4, F8).
 *
 * <h2>How a rank is computed</h2>
 * <pre>
 *   rank = 1
 *        + (players with a strictly higher score)      &lt;- Fenwick tree, O(log S)
 *        + (players on the same score with a lower seq) &lt;- per-score sorted set
 * </pre>
 *
 * <p>The second term is O(k) in the number of players sharing that exact score.
 * That term is the reason this class keeps a set per score rather than a single
 * counter: at a coarse score domain a thousand players can share one value, and
 * the tie-break then decides most of the board rather than a rare edge (F12).
 *
 * <h2>Cost</h2>
 * <p>{@code int[1_000_002]} is ~4 MB per contest, against the ~15 MB the rank
 * cache it replaces was already budgeted.
 *
 * <h2>Concurrency</h2>
 * <p>A single {@link ReentrantReadWriteLock} guards all three structures so they
 * are never observed mid-update against each other. Writers hold it for roughly
 * twenty array writes plus a tree-set insert; readers do not exclude each other.
 * This class is authoritative only for <em>rank</em> — Postgres remains the source
 * of truth for scores, and this index is rebuilt from it on startup.
 */
public final class RankIndex {

    /** Fenwick slot i holds the count of players on score i-1. */
    private final int[] tree;
    private final int scoreSlots;

    private final Map<String, Placement> byUser = new HashMap<>();
    private final Map<Integer, NavigableSet<Long>> seqsByScore = new HashMap<>();
    private int total;

    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();

    /** Where one player currently sits. */
    public record Placement(int score, long seq) {
    }

    public RankIndex() {
        this(Entry.MAX_SCORE);
    }

    public RankIndex(int maxScore) {
        if (maxScore < 0) {
            throw new IllegalArgumentException("maxScore must not be negative");
        }
        this.scoreSlots = maxScore + 1;
        this.tree = new int[scoreSlots + 1];
    }

    /**
     * Records a player's entry, keeping whichever of the two is better.
     *
     * <p>The conditional-improvement check here mirrors the upsert's {@code WHERE}
     * clause exactly. It has to: two requests for the same player can commit in
     * one order and reach this index in the other, and without the check the
     * index would settle on the loser while the database holds the winner.
     * Applying only strict improvements makes the outcome independent of arrival
     * order, so the index converges on the same row the database holds.
     *
     * @return true if this entry was applied, false if it was not an improvement
     */
    public boolean put(String userId, int score, long seq) {
        lock.writeLock().lock();
        try {
            Placement existing = byUser.get(userId);
            if (existing != null) {
                if (!EntryOrdering.isBetter(score, seq, existing.score(), existing.seq())) {
                    return false;
                }
                remove(existing);
            }
            add(userId, score, seq);
            return true;
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * This player's current rank, 1-based, or empty if they have not submitted.
     *
     * <p>The rank is over <em>submitters</em>, not over everyone registered for
     * the contest: a player who has not submitted has no rank at all, which is
     * the {@code not found} case in the brief's signature.
     */
    public OptionalInt rankOf(String userId) {
        lock.readLock().lock();
        try {
            Placement me = byUser.get(userId);
            if (me == null) {
                return OptionalInt.empty();
            }
            int strictlyAbove = total - countAtOrBelow(me.score());
            NavigableSet<Long> sameScore = seqsByScore.get(me.score());
            int aheadOnTieBreak = sameScore == null ? 0 : sameScore.headSet(me.seq(), false).size();
            return OptionalInt.of(strictlyAbove + aheadOnTieBreak + 1);
        } finally {
            lock.readLock().unlock();
        }
    }

    public java.util.Optional<Placement> placementOf(String userId) {
        lock.readLock().lock();
        try {
            return java.util.Optional.ofNullable(byUser.get(userId));
        } finally {
            lock.readLock().unlock();
        }
    }

    /** How many players have submitted at least once. */
    public int submitterCount() {
        lock.readLock().lock();
        try {
            return total;
        } finally {
            lock.readLock().unlock();
        }
    }

    public void clear() {
        lock.writeLock().lock();
        try {
            java.util.Arrays.fill(tree, 0);
            byUser.clear();
            seqsByScore.clear();
            total = 0;
        } finally {
            lock.writeLock().unlock();
        }
    }

    // --- internals; all callers already hold the write lock -----------------

    private void add(String userId, int score, long seq) {
        byUser.put(userId, new Placement(score, seq));
        seqsByScore.computeIfAbsent(score, s -> new TreeSet<>()).add(seq);
        fenwickAdd(score, 1);
        total++;
    }

    private void remove(Placement placement) {
        NavigableSet<Long> bucket = seqsByScore.get(placement.score());
        if (bucket != null) {
            bucket.remove(placement.seq());
            if (bucket.isEmpty()) {
                seqsByScore.remove(placement.score());
            }
        }
        fenwickAdd(placement.score(), -1);
        total--;
    }

    private void fenwickAdd(int score, int delta) {
        if (score < 0 || score >= scoreSlots) {
            throw new IllegalArgumentException("score out of range: " + score);
        }
        for (int i = score + 1; i <= scoreSlots; i += i & -i) {
            tree[i] += delta;
        }
    }

    /** Number of players whose score is &lt;= the given score. */
    private int countAtOrBelow(int score) {
        int sum = 0;
        for (int i = score + 1; i > 0; i -= i & -i) {
            sum += tree[i];
        }
        return sum;
    }
}
