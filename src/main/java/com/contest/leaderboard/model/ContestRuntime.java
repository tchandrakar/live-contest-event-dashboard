package com.contest.leaderboard.model;

import java.util.concurrent.atomic.AtomicLong;

/**
 * The in-heap state one live contest needs: its exact rank index, and the
 * counter that hands out the tie-break key.
 *
 * <p><b>Why a counter and not a timestamp.</b> {@code seq} is allocated at
 * admission, is strictly increasing within a contest, and is unique. Those three
 * properties are the whole point:
 *
 * <ul>
 *   <li>Ordering stops depending on the wall clock. An NTP step, a leap-second
 *       smear or a VM pause can move {@code submitted_at} backwards; it cannot
 *       move {@code seq} backwards, so two submissions can never swap places on
 *       the board because the clock jumped between them (F11).</li>
 *   <li>The tie-break stays a tie-break. At the design's target rate a
 *       millisecond timestamp collides constantly — ten submissions can share one
 *       stamp — and the comparator then falls through to {@code userId}, which
 *       ranks players alphabetically rather than by when they scored. A counter
 *       never collides, so {@code userId} stays what it is meant to be: a last
 *       resort that in practice never fires (F12).</li>
 * </ul>
 *
 * <p><b>Why it is seeded.</b> The counter lives in heap and dies with the
 * process. Restarting at zero would mint sequence numbers that compare
 * <em>ahead</em> of every row already stored, so a post-restart submission would
 * beat an earlier one at equal score and the board would reorder itself across a
 * bounce. Seeding from the stored {@code MAX(seq)} for the contest keeps the
 * sequence globally increasing across restarts, which is what makes ordering
 * consistent with the rows Postgres already holds.
 *
 * <p>{@link AtomicLong} is sufficient because allocation is the only contended
 * operation and it needs no coordination with anything else: gaps are harmless
 * (a rejected or rolled-back submission simply burns a number), only the order
 * matters.
 */
public final class ContestRuntime {

    private final RankIndex rankIndex;
    private final AtomicLong seq;

    public ContestRuntime(RankIndex rankIndex, long initialSeq) {
        this.rankIndex = rankIndex;
        this.seq = new AtomicLong(initialSeq);
    }

    public RankIndex rankIndex() {
        return rankIndex;
    }

    /** Allocates the next tie-break key. Called once per admitted submission. */
    public long nextSeq() {
        return seq.incrementAndGet();
    }

    public long currentSeq() {
        return seq.get();
    }
}
