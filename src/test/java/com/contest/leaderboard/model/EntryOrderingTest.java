package com.contest.leaderboard.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The ordering rule is duplicated in four places (comparator, rank index, the
 * upsert WHERE clause, the ROW_NUMBER in finalisation) and a disagreement between
 * them ranks people wrongly in silence. These tests pin the comparator and prove
 * {@code isBetter} is the same relation expressed as a predicate.
 */
class EntryOrderingTest {

    private static final Instant T = Instant.parse("2026-08-12T10:00:00Z");

    private static Entry entry(String userId, int score, long seq) {
        return new Entry("c1", userId, score, seq, T, T);
    }

    // ---------------------------------------------------------------- comparator

    @Test
    @DisplayName("higher score sorts first, whatever the seq")
    void higherScoreFirst() {
        var strong = entry("z", 900, 999);   // worst possible tie-breaks
        var weak = entry("a", 100, 1);       // best possible tie-breaks
        assertTrue(EntryOrdering.COMPARATOR.compare(strong, weak) < 0);
        assertTrue(EntryOrdering.COMPARATOR.compare(weak, strong) > 0);
    }

    @Test
    @DisplayName("equal score: the lower seq (earlier arrival) sorts first")
    void lowerSeqFirstAtEqualScore() {
        var early = entry("z", 500, 7);
        var late = entry("a", 500, 8);
        assertTrue(EntryOrdering.COMPARATOR.compare(early, late) < 0);
        assertTrue(EntryOrdering.COMPARATOR.compare(late, early) > 0);
    }

    @Test
    @DisplayName("equal score and seq: the lower userId sorts first")
    void lowerUserIdFirstAtEqualScoreAndSeq() {
        // Unreachable inside one contest because seq is unique there; it exists so
        // the order stays total when entries are compared across contests.
        var alice = entry("alice", 500, 7);
        var bob = entry("bob", 500, 7);
        assertTrue(EntryOrdering.COMPARATOR.compare(alice, bob) < 0);
        assertTrue(EntryOrdering.COMPARATOR.compare(bob, alice) > 0);
        assertEquals(0, EntryOrdering.COMPARATOR.compare(alice, alice));
    }

    @Test
    @DisplayName("sorting a shuffled board applies all three keys in order")
    void sortsWholeBoardByAllThreeKeys() {
        var expected = List.of(
                entry("zeta", 900, 3),      // top score
                entry("bob", 500, 1),       // equal score, lowest seq
                entry("alice", 500, 4),     // equal score, higher seq -> below bob
                entry("bella", 500, 9),     // same score, same seq as carol...
                entry("carol", 500, 9),     // ...so userId decides
                entry("dave", 0, 2));       // floor score sorts last

        var shuffled = new ArrayList<>(expected);
        Collections.shuffle(shuffled, new Random(20260812L));
        shuffled.sort(EntryOrdering.COMPARATOR);

        assertEquals(expected, shuffled);
    }

    @Test
    @DisplayName("distinct entries never compare equal, so ranks are dense and unique")
    void comparatorIsTotalOverDistinctEntries() {
        var board = List.of(
                entry("a", 500, 1), entry("b", 500, 1), entry("a", 500, 2),
                entry("a", 501, 1), entry("c", 0, Long.MAX_VALUE));
        for (var left : board) {
            for (var right : board) {
                if (left.equals(right)) {
                    continue;
                }
                assertNotEquals(0, EntryOrdering.COMPARATOR.compare(left, right),
                        () -> left + " compared equal to " + right);
            }
        }
    }

    // ------------------------------------------------------------------ isBetter

    /** candidate (score, seq) vs incumbent (score, seq), and whether it should win. */
    record Case(int candScore, long candSeq, int incScore, long incSeq, boolean better) {
        @Override
        public String toString() {
            return "(%d,%d) vs (%d,%d) -> %s".formatted(candScore, candSeq, incScore, incSeq, better);
        }
    }

    static Stream<Case> cases() {
        return Stream.of(
                // score dominates seq in both directions
                new Case(900, 999, 100, 1, true),
                new Case(100, 1, 900, 999, false),
                new Case(501, 50, 500, 50, true),
                new Case(500, 50, 501, 50, false),
                // equal score: earlier arrival (lower seq) wins
                new Case(500, 1, 500, 2, true),
                new Case(500, 2, 500, 1, false),
                // a replay of the identical submission is not an improvement
                new Case(500, 7, 500, 7, false),
                // score floor and ceiling behave like any other value
                new Case(Entry.MIN_SCORE, 1, Entry.MIN_SCORE, 2, true),
                new Case(Entry.MIN_SCORE, 2, Entry.MIN_SCORE, 1, false),
                new Case(Entry.MAX_SCORE, 900, Entry.MAX_SCORE - 1, 1, true),
                new Case(Entry.MAX_SCORE - 1, 1, Entry.MAX_SCORE, 900, false),
                // wide seq range: the comparison must not be a subtraction that overflows
                new Case(500, 0, 500, Long.MAX_VALUE, true),
                new Case(500, Long.MAX_VALUE, 500, 0, false));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    @DisplayName("isBetter matches the table and agrees with COMPARATOR")
    void isBetterAgreesWithComparator(Case c) {
        assertEquals(c.better(),
                EntryOrdering.isBetter(c.candScore(), c.candSeq(), c.incScore(), c.incSeq()),
                "isBetter disagrees with the table");

        // Same userId on both sides so the third comparator key can never break the
        // tie: what is left is exactly the (score, seq) relation isBetter implements.
        var candidate = entry("u1", c.candScore(), c.candSeq());
        var incumbent = entry("u1", c.incScore(), c.incSeq());
        assertEquals(c.better(), EntryOrdering.COMPARATOR.compare(candidate, incumbent) < 0,
                "COMPARATOR disagrees with isBetter");
    }

    @Test
    @DisplayName("isBetter is irreflexive: an entry never beats itself")
    void isBetterIsIrreflexive() {
        // This is what makes a duplicate delivery a no-op rather than a rewrite.
        for (var p : placements()) {
            assertFalse(EntryOrdering.isBetter(p.score(), p.seq(), p.score(), p.seq()),
                    () -> p + " beat itself");
        }
    }

    @Test
    @DisplayName("isBetter is antisymmetric: for distinct placements exactly one direction wins")
    void isBetterIsAntisymmetric() {
        var placements = placements();
        for (var left : placements) {
            for (var right : placements) {
                if (left.equals(right)) {
                    continue;
                }
                boolean forward = EntryOrdering.isBetter(left.score(), left.seq(), right.score(), right.seq());
                boolean backward = EntryOrdering.isBetter(right.score(), right.seq(), left.score(), left.seq());
                assertNotEquals(forward, backward,
                        () -> "not antisymmetric for " + left + " / " + right);
            }
        }
    }

    private record Placement(int score, long seq) {
        @Override
        public String toString() {
            return "(%d,%d)".formatted(score, seq);
        }
    }

    /** Distinct (score, seq) pairs — seq is unique per contest, so all pairs are comparable. */
    private static List<Placement> placements() {
        var out = new ArrayList<Placement>();
        for (int score : new int[] {Entry.MIN_SCORE, 1, 500, Entry.MAX_SCORE - 1, Entry.MAX_SCORE}) {
            for (long seq : new long[] {0L, 1L, 42L, Long.MAX_VALUE}) {
                out.add(new Placement(score, seq));
            }
        }
        return List.copyOf(out);
    }
}
