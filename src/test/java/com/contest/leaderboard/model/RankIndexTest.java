package com.contest.leaderboard.model;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Unit tests for the in-heap Fenwick rank index (ARCHITECTURE-REVIEW.md F2/F4/F8).
 *
 * <p>The index is the only thing that answers "what rank am I" while a contest is
 * live, so a silent off-by-one here does not fail loudly — it just ranks people
 * wrongly. The randomised cross-check against {@link EntryOrdering#COMPARATOR} is
 * the test that actually earns its keep: it compares the tree's answer against a
 * brute-force sort of the same data, which is the only oracle that a Fenwick
 * indexing bug cannot also be wrong in the same direction.
 */
class RankIndexTest {

    private static final Instant T0 = Instant.parse("2026-08-12T10:00:00Z");

    // Deterministic: a randomised test that cannot be replayed is a flake, not a test.
    private static final long SEED = 20260812L;

    // --- helpers ------------------------------------------------------------

    private static int rankOf(RankIndex index, String userId) {
        OptionalInt rank = index.rankOf(userId);
        assertTrue(rank.isPresent(), () -> "expected a rank for " + userId);
        return rank.getAsInt();
    }

    private static Entry entry(String userId, int score, long seq) {
        return new Entry("c1", userId, score, seq, T0, T0);
    }

    /** Brute-force oracle: rank is the 1-based position in COMPARATOR order. */
    private static Map<String, Integer> ranksBySorting(List<Entry> best) {
        List<Entry> ordered = new ArrayList<>(best);
        ordered.sort(EntryOrdering.COMPARATOR);
        Map<String, Integer> ranks = new HashMap<>();
        for (int i = 0; i < ordered.size(); i++) {
            ranks.put(ordered.get(i).userId(), i + 1);
        }
        return ranks;
    }

    /** Mirrors {@link RankIndex#put} merge semantics with the shared rule. */
    private static Map<String, Entry> bestPerUser(List<Entry> submissions) {
        Map<String, Entry> best = new HashMap<>();
        for (Entry e : submissions) {
            best.merge(e.userId(), e, (incumbent, candidate) ->
                    EntryOrdering.isBetter(candidate.score(), candidate.seq(),
                            incumbent.score(), incumbent.seq())
                            ? candidate
                            : incumbent);
        }
        return best;
    }

    @Nested
    @DisplayName("basic ranking")
    class BasicRanking {

        @Test
        @DisplayName("a single player is rank 1")
        void singlePlayerIsRankOne() {
            var index = new RankIndex(1_000);
            assertTrue(index.put("u1", 42, 1L));

            assertEquals(1, rankOf(index, "u1"));
            assertEquals(1, index.submitterCount());
            assertEquals(new RankIndex.Placement(42, 1L), index.placementOf("u1").orElseThrow());
        }

        @Test
        @DisplayName("strictly descending scores rank 1..n")
        void strictlyDescendingScoresRankOneToN() {
            var index = new RankIndex(1_000);
            int n = 25;
            for (int i = 0; i < n; i++) {
                // Highest score first, so expected rank == insertion order.
                index.put("u" + i, 900 - i, i + 1);
            }

            for (int i = 0; i < n; i++) {
                assertEquals(i + 1, rankOf(index, "u" + i));
            }
            assertEquals(n, index.submitterCount());
        }

        @Test
        @DisplayName("strictly ascending inserts still rank by score, not arrival")
        void ascendingInsertOrderDoesNotAffectRank() {
            var index = new RankIndex(1_000);
            index.put("last", 10, 1L);
            index.put("middle", 20, 2L);
            index.put("first", 30, 3L);

            assertEquals(1, rankOf(index, "first"));
            assertEquals(2, rankOf(index, "middle"));
            assertEquals(3, rankOf(index, "last"));
        }

        @Test
        @DisplayName("at equal scores the lower seq ranks first")
        void lowerSeqWinsAtEqualScore() {
            var index = new RankIndex(1_000);
            // Inserted worst-seq-first to prove the order comes from seq, not arrival.
            index.put("late", 500, 30L);
            index.put("early", 500, 10L);
            index.put("middle", 500, 20L);

            assertEquals(1, rankOf(index, "early"));
            assertEquals(2, rankOf(index, "middle"));
            assertEquals(3, rankOf(index, "late"));
        }

        @Test
        @DisplayName("a tie block sits below everyone above it and above everyone below it")
        void tieBlockIsBracketedCorrectly() {
            var index = new RankIndex(1_000);
            index.put("top", 900, 1L);
            index.put("tieA", 500, 5L);
            index.put("tieB", 500, 6L);
            index.put("tieC", 500, 7L);
            index.put("bottom", 100, 9L);

            assertEquals(1, rankOf(index, "top"));
            assertEquals(2, rankOf(index, "tieA"));
            assertEquals(3, rankOf(index, "tieB"));
            assertEquals(4, rankOf(index, "tieC"));
            assertEquals(5, rankOf(index, "bottom"));
        }

        @Test
        @DisplayName("rankOf on an unknown user is empty")
        void rankOfUnknownUserIsEmpty() {
            var index = new RankIndex(1_000);
            index.put("u1", 10, 1L);

            assertEquals(OptionalInt.empty(), index.rankOf("nobody"));
            assertTrue(index.placementOf("nobody").isEmpty());
        }

        @Test
        @DisplayName("an empty index has no submitters and no ranks")
        void emptyIndexIsEmpty() {
            var index = new RankIndex(1_000);

            assertEquals(0, index.submitterCount());
            assertEquals(OptionalInt.empty(), index.rankOf("u1"));
        }
    }

    @Nested
    @DisplayName("improvement semantics")
    class ImprovementSemantics {

        @Test
        @DisplayName("a strictly higher score is applied")
        void higherScoreIsApplied() {
            var index = new RankIndex(1_000);
            index.put("u1", 100, 1L);

            assertTrue(index.put("u1", 101, 2L));
            assertEquals(new RankIndex.Placement(101, 2L), index.placementOf("u1").orElseThrow());
        }

        @Test
        @DisplayName("a lower score is rejected and the better entry is kept")
        void lowerScoreIsRejected() {
            var index = new RankIndex(1_000);
            index.put("u1", 900, 1L);

            assertFalse(index.put("u1", 100, 2L));
            assertEquals(new RankIndex.Placement(900, 1L), index.placementOf("u1").orElseThrow());
            assertEquals(1, index.submitterCount());
        }

        @Test
        @DisplayName("an equal score with a later seq is rejected and the better entry is kept")
        void equalScoreWithLaterSeqIsRejected() {
            var index = new RankIndex(1_000);
            index.put("u1", 500, 10L);

            assertFalse(index.put("u1", 500, 11L));
            assertEquals(new RankIndex.Placement(500, 10L), index.placementOf("u1").orElseThrow());
        }

        @Test
        @DisplayName("an identical resubmission is rejected — put is idempotent")
        void identicalResubmissionIsRejected() {
            var index = new RankIndex(1_000);
            index.put("u1", 500, 10L);

            assertFalse(index.put("u1", 500, 10L));
            assertEquals(1, index.submitterCount());
            assertEquals(1, rankOf(index, "u1"));
        }

        @Test
        @DisplayName("an equal score with an earlier seq is applied — out-of-order arrival converges")
        void equalScoreWithEarlierSeqIsApplied() {
            var index = new RankIndex(1_000);
            index.put("winner", 500, 20L);
            index.put("rival", 500, 15L);
            assertEquals(2, rankOf(index, "winner"));

            // Same score reaching the index late but with the earlier seq: this is the
            // commit-order-vs-arrival-order case the conditional put exists for.
            assertTrue(index.put("winner", 500, 10L));
            assertEquals(new RankIndex.Placement(500, 10L), index.placementOf("winner").orElseThrow());
            assertEquals(1, rankOf(index, "winner"));
            assertEquals(2, rankOf(index, "rival"));
        }

        @Test
        @DisplayName("a rejected put leaves every other player's rank untouched")
        void rejectedPutDoesNotDisturbTheBoard() {
            var index = new RankIndex(1_000);
            index.put("a", 300, 1L);
            index.put("b", 200, 2L);
            index.put("c", 100, 3L);

            assertFalse(index.put("b", 50, 4L));

            assertEquals(1, rankOf(index, "a"));
            assertEquals(2, rankOf(index, "b"));
            assertEquals(3, rankOf(index, "c"));
            assertEquals(3, index.submitterCount());
        }

        @Test
        @DisplayName("improving a score moves the player up and everyone passed down by one")
        void improvementShiftsThePassedPlayersDown() {
            var index = new RankIndex(1_000);
            index.put("a", 100, 1L);
            index.put("b", 90, 2L);
            index.put("c", 80, 3L);
            index.put("d", 70, 4L);
            index.put("e", 60, 5L);
            assertEquals(5, rankOf(index, "e"));

            // e jumps from 60 to 85: it passes d and c, and nobody else moves.
            assertTrue(index.put("e", 85, 6L));

            assertEquals(1, rankOf(index, "a"));   // unchanged, above the jump
            assertEquals(2, rankOf(index, "b"));   // unchanged, above the jump
            assertEquals(3, rankOf(index, "e"));   // up from 5
            assertEquals(4, rankOf(index, "c"));   // down by one
            assertEquals(5, rankOf(index, "d"));   // down by one
            assertEquals(5, index.submitterCount());
        }

        @Test
        @DisplayName("improving inside a tie block re-sorts only that block")
        void improvementWithinATieBlock() {
            var index = new RankIndex(1_000);
            index.put("x", 500, 10L);
            index.put("y", 500, 20L);
            index.put("z", 500, 30L);
            assertEquals(3, rankOf(index, "z"));

            // Same score, earlier seq: z should leapfrog to the head of the block.
            assertTrue(index.put("z", 500, 5L));

            assertEquals(1, rankOf(index, "z"));
            assertEquals(2, rankOf(index, "x"));
            assertEquals(3, rankOf(index, "y"));
        }

        @Test
        @DisplayName("an improvement does not change the submitter count")
        void improvementDoesNotChangeSubmitterCount() {
            var index = new RankIndex(1_000);
            index.put("u1", 10, 1L);
            index.put("u1", 20, 2L);
            index.put("u1", 30, 3L);

            assertEquals(1, index.submitterCount());
            assertEquals(1, rankOf(index, "u1"));
        }
    }

    @Nested
    @DisplayName("counting and lifecycle")
    class CountingAndLifecycle {

        @Test
        @DisplayName("submitterCount tracks distinct users, not submissions")
        void submitterCountTracksDistinctUsers() {
            var index = new RankIndex(1_000);
            for (int i = 1; i <= 5; i++) {
                index.put("u1", i * 10, i);          // five submissions, one user
            }
            for (int i = 6; i <= 10; i++) {
                index.put("u2", 100 - i, i);         // four of these are rejected
            }

            assertEquals(2, index.submitterCount());
        }

        @Test
        @DisplayName("clear() empties the index and it is reusable afterwards")
        void clearEmptiesTheIndex() {
            var index = new RankIndex(1_000);
            index.put("a", 900, 1L);
            index.put("b", 800, 2L);
            index.put("c", 700, 3L);

            index.clear();

            assertEquals(0, index.submitterCount());
            assertEquals(OptionalInt.empty(), index.rankOf("a"));
            assertTrue(index.placementOf("b").isEmpty());

            // The Fenwick tree must be zeroed, not merely detached from the maps:
            // a stale count would make the first post-clear rank too large.
            index.put("d", 10, 9L);
            assertEquals(1, index.submitterCount());
            assertEquals(1, rankOf(index, "d"));

            index.put("e", 20, 10L);
            assertEquals(1, rankOf(index, "e"));
            assertEquals(2, rankOf(index, "d"));
        }

        @Test
        @DisplayName("clear() on an already empty index is a no-op")
        void clearOnEmptyIndexIsHarmless() {
            var index = new RankIndex(1_000);
            assertDoesNotThrow(index::clear);
            assertEquals(0, index.submitterCount());
        }
    }

    @Nested
    @DisplayName("score boundaries")
    class ScoreBoundaries {

        @Test
        @DisplayName("MIN_SCORE and MAX_SCORE both work and rank against each other")
        void minAndMaxScoreRankAgainstEachOther() {
            var index = new RankIndex();   // full Entry.MAX_SCORE domain
            index.put("floor", Entry.MIN_SCORE, 1L);
            index.put("ceiling", Entry.MAX_SCORE, 2L);
            index.put("middle", Entry.MAX_SCORE / 2, 3L);

            assertEquals(1, rankOf(index, "ceiling"));
            assertEquals(2, rankOf(index, "middle"));
            assertEquals(3, rankOf(index, "floor"));
            assertEquals(3, index.submitterCount());
        }

        @Test
        @DisplayName("everyone on MAX_SCORE is ordered by seq")
        void tiesAtTheTopOfTheDomain() {
            var index = new RankIndex();
            index.put("c", Entry.MAX_SCORE, 3L);
            index.put("a", Entry.MAX_SCORE, 1L);
            index.put("b", Entry.MAX_SCORE, 2L);

            assertEquals(1, rankOf(index, "a"));
            assertEquals(2, rankOf(index, "b"));
            assertEquals(3, rankOf(index, "c"));
        }

        @Test
        @DisplayName("everyone on MIN_SCORE is ordered by seq")
        void tiesAtTheBottomOfTheDomain() {
            var index = new RankIndex();
            index.put("c", Entry.MIN_SCORE, 3L);
            index.put("a", Entry.MIN_SCORE, 1L);
            index.put("b", Entry.MIN_SCORE, 2L);

            assertEquals(1, rankOf(index, "a"));
            assertEquals(2, rankOf(index, "b"));
            assertEquals(3, rankOf(index, "c"));
        }

        @Test
        @DisplayName("a player improving from 0 to MAX_SCORE goes to rank 1")
        void zeroToMaxGoesToRankOne() {
            var index = new RankIndex();
            index.put("hero", Entry.MIN_SCORE, 1L);
            index.put("a", 900_000, 2L);
            index.put("b", 500_000, 3L);
            index.put("c", 1, 4L);
            assertEquals(4, rankOf(index, "hero"));

            assertTrue(index.put("hero", Entry.MAX_SCORE, 5L));

            assertEquals(1, rankOf(index, "hero"));
            assertEquals(2, rankOf(index, "a"));
            assertEquals(3, rankOf(index, "b"));
            assertEquals(4, rankOf(index, "c"));
            assertEquals(4, index.submitterCount());
        }

        @Test
        @DisplayName("a score outside the configured domain is rejected")
        void scoreOutsideDomainIsRejected() {
            var index = new RankIndex(100);

            assertThrows(IllegalArgumentException.class, () -> index.put("u1", 101, 1L));
            assertThrows(IllegalArgumentException.class, () -> index.put("u2", -1, 2L));
            assertDoesNotThrow(() -> index.put("u3", 100, 3L));
        }

        @Test
        @DisplayName("a negative maxScore is rejected at construction")
        void negativeMaxScoreIsRejected() {
            assertThrows(IllegalArgumentException.class, () -> new RankIndex(-1));
            assertDoesNotThrow(() -> new RankIndex(0));
        }

        @Test
        @DisplayName("a single-slot domain still ranks by seq")
        void singleSlotDomain() {
            var index = new RankIndex(0);
            index.put("b", 0, 2L);
            index.put("a", 0, 1L);

            assertEquals(1, rankOf(index, "a"));
            assertEquals(2, rankOf(index, "b"));
        }
    }

    @Nested
    @DisplayName("randomised cross-check against EntryOrdering")
    class RandomisedCrossCheck {

        /**
         * The Fenwick indexing itself is what this test exists for: an off-by-one in
         * {@code fenwickAdd}/{@code countAtOrBelow} produces ranks that are internally
         * plausible and still wrong, so the only trustworthy oracle is a full sort of
         * the same data under the shared comparator.
         */
        @Test
        @DisplayName("every rank matches a brute-force sort (one submission per user)")
        void randomSingleSubmissionsMatchSortedOrder() {
            var rnd = new Random(SEED);
            int maxScore = 500;          // deliberately coarse: forces heavy tie blocks
            int users = 4_000;
            var index = new RankIndex(maxScore);

            // Unique seqs, shuffled, so arrival order and seq order disagree.
            List<Long> seqs = new ArrayList<>(users);
            for (long s = 1; s <= users; s++) {
                seqs.add(s);
            }
            Collections.shuffle(seqs, rnd);

            List<Entry> submitted = new ArrayList<>(users);
            for (int i = 0; i < users; i++) {
                Entry e = entry("u" + i, rnd.nextInt(maxScore + 1), seqs.get(i));
                submitted.add(e);
                assertTrue(index.put(e.userId(), e.score(), e.seq()));
            }

            assertEquals(users, index.submitterCount());

            Map<String, Integer> expected = ranksBySorting(submitted);
            for (Entry e : submitted) {
                assertEquals(expected.get(e.userId()).intValue(), rankOf(index, e.userId()),
                        () -> "rank mismatch for " + e.userId() + " " + e);
            }
        }

        /**
         * The same cross-check, but with users resubmitting. This exercises the
         * remove-then-add path — a Fenwick decrement bug only shows up once entries
         * are moved between score slots, not merely inserted.
         */
        @Test
        @DisplayName("every rank matches a brute-force sort (many submissions per user)")
        void randomRepeatedSubmissionsMatchSortedOrder() {
            var rnd = new Random(SEED + 1);
            int maxScore = 300;
            int users = 800;
            int submissions = 6_000;
            var index = new RankIndex(maxScore);

            List<Long> seqs = new ArrayList<>(submissions);
            for (long s = 1; s <= submissions; s++) {
                seqs.add(s);
            }
            Collections.shuffle(seqs, rnd);

            List<Entry> all = new ArrayList<>(submissions);
            Set<String> seen = new LinkedHashSet<>();
            for (int i = 0; i < submissions; i++) {
                Entry e = entry("u" + rnd.nextInt(users), rnd.nextInt(maxScore + 1), seqs.get(i));
                all.add(e);
                seen.add(e.userId());
                index.put(e.userId(), e.score(), e.seq());
            }

            assertEquals(seen.size(), index.submitterCount(),
                    "submitterCount must count distinct users, not submissions");

            Map<String, Entry> best = bestPerUser(all);
            assertEquals(best.size(), index.submitterCount());

            // The index must hold exactly the entry the merge rule selects — the same
            // row the conditional upsert would have left in Postgres.
            for (Entry e : best.values()) {
                assertEquals(new RankIndex.Placement(e.score(), e.seq()),
                        index.placementOf(e.userId()).orElseThrow(),
                        () -> "placement mismatch for " + e.userId());
            }

            Map<String, Integer> expected = ranksBySorting(new ArrayList<>(best.values()));
            for (String userId : best.keySet()) {
                assertEquals(expected.get(userId).intValue(), rankOf(index, userId),
                        () -> "rank mismatch for " + userId);
            }
        }
    }

    @Nested
    @DisplayName("concurrency")
    class Concurrency {

        @Test
        @Timeout(60)
        @DisplayName("concurrent puts (disjoint users) and reads stay consistent")
        void concurrentPutsAndReads() throws Exception {
            int writers = 8;
            int readers = 4;
            int usersPerWriter = 300;
            int totalUsers = writers * usersPerWriter;
            int maxScore = 5_000;

            var index = new RankIndex(maxScore);
            var seqSource = new AtomicLong();
            var writersDone = new AtomicBoolean(false);
            var start = new CountDownLatch(1);
            var observations = new AtomicLong();

            ExecutorService pool = Executors.newFixedThreadPool(writers + readers);
            List<Future<?>> futures = new ArrayList<>(writers + readers);
            try {
                for (int w = 0; w < writers; w++) {
                    int writerId = w;
                    futures.add(pool.submit((Callable<Void>) () -> {
                        start.await();
                        var rnd = new Random(SEED + writerId);
                        for (int i = 0; i < usersPerWriter; i++) {
                            String userId = "w" + writerId + "-u" + i;
                            // Three attempts per user: the later two exercise the
                            // remove-then-add path under contention.
                            index.put(userId, rnd.nextInt(maxScore + 1), seqSource.incrementAndGet());
                            index.put(userId, rnd.nextInt(maxScore + 1), seqSource.incrementAndGet());
                            index.put(userId, rnd.nextInt(maxScore + 1), seqSource.incrementAndGet());
                        }
                        return null;
                    }));
                }

                for (int r = 0; r < readers; r++) {
                    int readerId = r;
                    futures.add(pool.submit((Callable<Void>) () -> {
                        start.await();
                        var rnd = new Random(SEED - readerId);
                        long seen = 0;
                        // The interrupt check is the escape hatch: if a writer blows up,
                        // writersDone never flips, and shutdownNow() must still be able
                        // to stop the readers so the writer's exception is what surfaces.
                        while (!writersDone.get() && !Thread.currentThread().isInterrupted()) {
                            int w = rnd.nextInt(writers);
                            int i = rnd.nextInt(usersPerWriter);
                            OptionalInt rank = index.rankOf("w" + w + "-u" + i);
                            if (rank.isEmpty()) {
                                continue;   // that user has not been written yet
                            }
                            // Read the count AFTER the rank. The population only ever
                            // grows here (disjoint users, improvements are atomic under
                            // the write lock), so this bound can never be spuriously
                            // violated by interleaving — a violation is a real bug.
                            int count = index.submitterCount();
                            int value = rank.getAsInt();
                            if (value < 1 || value > count) {
                                throw new AssertionError(
                                        "rank " + value + " outside [1, " + count + "]");
                            }
                            seen++;
                        }
                        observations.addAndGet(seen);
                        return null;
                    }));
                }

                start.countDown();
                try {
                    for (int i = 0; i < writers; i++) {
                        futures.get(i).get(50, TimeUnit.SECONDS);
                    }
                } finally {
                    // Must happen even when a writer failed, or the readers never stop.
                    writersDone.set(true);
                }
                for (int i = writers; i < futures.size(); i++) {
                    futures.get(i).get(50, TimeUnit.SECONDS);
                }
            } finally {
                pool.shutdownNow();
                pool.awaitTermination(10, TimeUnit.SECONDS);
            }

            assertEquals(totalUsers, index.submitterCount(),
                    "every distinct user must be counted exactly once");
            assertTrue(observations.get() > 0, "readers never observed a rank");

            // Final state must be a dense permutation of 1..N: no duplicates, no gaps.
            // Duplicates here would mean a lost Fenwick decrement; gaps, a lost increment.
            var ranks = new boolean[totalUsers + 1];
            for (int w = 0; w < writers; w++) {
                for (int i = 0; i < usersPerWriter; i++) {
                    String userId = "w" + w + "-u" + i;
                    int rank = rankOf(index, userId);
                    assertTrue(rank >= 1 && rank <= totalUsers,
                            () -> "rank out of range for " + userId + ": " + rank);
                    assertFalse(ranks[rank], () -> "duplicate rank " + rank + " at " + userId);
                    ranks[rank] = true;
                    assertNotNull(index.placementOf(userId).orElseThrow());
                }
            }
        }
    }
}
