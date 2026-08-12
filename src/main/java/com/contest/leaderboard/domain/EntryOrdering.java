package com.contest.leaderboard.domain;

import java.util.Comparator;

/**
 * <b>The</b> ordering rule. Better entries sort first:
 *
 * <ol>
 *   <li>higher {@code score}</li>
 *   <li>then lower {@code seq} — the earlier arrival</li>
 *   <li>then lower {@code userId}</li>
 * </ol>
 *
 * <p>Because {@code seq} is unique within a contest, this is a total order: no
 * two entries ever compare equal, so ranks are dense and unique. The third key
 * exists to satisfy the brief's stable-by-userId requirement and to keep the
 * order total if entries are ever compared across contests.
 *
 * <p><b>This rule is written down in four places and they must agree exactly:</b>
 * here, {@code contest_entry_rank_idx} in V1__init.sql, the {@code ORDER BY} in
 * {@code EntryRepository#findTop}, and the {@code ROW_NUMBER()} in the
 * finalisation statement. They do not fail loudly when they disagree — the board
 * just quietly ranks people wrongly.
 */
public final class EntryOrdering {

    public static final Comparator<Entry> COMPARATOR = Comparator
            .comparingInt(Entry::score).reversed()
            .thenComparingLong(Entry::seq)
            .thenComparing(Entry::userId);

    private EntryOrdering() {
    }

    /**
     * True when {@code (candidateScore, candidateSeq)} beats {@code (incumbentScore, incumbentSeq)}.
     *
     * <p>This is the merge rule for a player's best attempt, and it is applied in
     * two places that must not diverge: the {@code WHERE} clause of the conditional
     * upsert, and {@link RankIndex#put}. A submission that is not strictly better
     * than what is already stored is a no-op, which is what makes duplicate and
     * out-of-order delivery harmless without a dedupe table.
     */
    public static boolean isBetter(int candidateScore, long candidateSeq,
                                   int incumbentScore, long incumbentSeq) {
        if (candidateScore != incumbentScore) {
            return candidateScore > incumbentScore;
        }
        return candidateSeq < incumbentSeq;
    }
}
