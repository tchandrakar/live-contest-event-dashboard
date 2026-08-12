package com.contest.leaderboard.integration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.contest.leaderboard.model.Entry;
import com.contest.leaderboard.model.EntryOrdering;
import com.contest.leaderboard.model.RankedEntry;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * The requirement this file exists for: {@code getLeaderboard} must stay correct under
 * concurrent submits — no lost updates, and no wrong top-N caused by a race.
 *
 * <p>There is no application-level lock anywhere in this system. The entire concurrency
 * argument rests on one statement: {@code ON CONFLICT (contest_id, user_id) DO UPDATE
 * ... WHERE (new is better)} takes a Postgres row lock on that player and overwrites
 * only on a strict improvement, so two concurrent submissions for the same player
 * serialise on that row. These tests are what makes that claim falsifiable — every one
 * of them fails if the {@code WHERE} clause is dropped or the lock assumption is wrong.
 *
 * <p>Threads are released together from a {@link CountDownLatch} so the writes genuinely
 * overlap rather than queueing behind each other's startup.
 */
class ConcurrentSubmitIT extends PostgresIntegrationTest {

    private static final AtomicInteger CONTEST_IDS = new AtomicInteger();

    @Test
    @DisplayName("many concurrent submissions for one player leave exactly their best score")
    void concurrentSubmissionsForOnePlayerKeepTheBest() throws Exception {
        String contestId = freshContest();
        int threads = 50;
        int perThread = 40;
        var random = new Random(20260812L);

        // Precompute the scores so the expected maximum is known independently of
        // whatever order the threads actually ran in.
        List<Integer> scores = IntStream.range(0, threads * perThread)
                .map(i -> random.nextInt(1_000_000))
                .boxed()
                .collect(Collectors.toList());
        int expectedBest = scores.stream().mapToInt(Integer::intValue).max().orElseThrow();

        runConcurrently(threads, thread -> {
            for (int i = 0; i < perThread; i++) {
                submitWithBackpressureRetry(contestId, "solo", scores.get(thread * perThread + i));
            }
        });

        Entry stored = entries.find(contestId, "solo").orElseThrow();
        assertEquals(expectedBest, stored.score(),
                "the surviving row must be the best score submitted, not the last one written");
        assertEquals(1, entryRows(contestId), "only ever one row per player");

        var rank = service.getMyRank(contestId, "solo");
        assertEquals(expectedBest, rank.score(), "the in-heap index agrees with the database");
        assertEquals(1, rank.rank(), "the only submitter is rank 1");
    }

    @Test
    @DisplayName("200 players submitting at once produce a dense, correctly ordered board")
    void concurrentSubmissionsAcrossPlayersProduceACorrectBoard() throws Exception {
        String contestId = freshContest();
        int players = 200;
        int perPlayer = 10;
        var random = new Random(70432L);

        Map<String, List<Integer>> plan = IntStream.range(0, players)
                .boxed()
                .collect(Collectors.toMap(
                        i -> "player" + i,
                        i -> IntStream.range(0, perPlayer)
                                .map(n -> random.nextInt(100_000))
                                .boxed()
                                .collect(Collectors.toList())));

        List<String> userIds = new ArrayList<>(plan.keySet());
        runConcurrently(players, index -> {
            String userId = userIds.get(index);
            for (int score : plan.get(userId)) {
                submitWithBackpressureRetry(contestId, userId, score);
            }
        });

        // Every player's stored score is their own maximum: no cross-player interference.
        for (var entry : plan.entrySet()) {
            int expected = entry.getValue().stream().mapToInt(Integer::intValue).max().orElseThrow();
            Entry stored = entries.find(contestId, entry.getKey()).orElseThrow();
            assertEquals(expected, stored.score(), "lost update for " + entry.getKey());
        }

        List<RankedEntry> board = service.getLeaderboard(contestId, 100);
        assertEquals(100, board.size(), "limit is honoured");

        // Ranks are dense and unique — the ordering is a total order, so there are no
        // shared positions and no gaps.
        List<Integer> ranks = board.stream().map(RankedEntry::rank).toList();
        assertEquals(IntStream.rangeClosed(1, 100).boxed().toList(), ranks,
                "ranks must be exactly 1..n with no duplicates and no gaps");

        // Scores descend down the board.
        for (int i = 1; i < board.size(); i++) {
            assertTrue(board.get(i - 1).score() >= board.get(i).score(),
                    "board is not ordered by score at position " + i);
        }
    }

    @Test
    @DisplayName("at equal scores the earlier arrival wins, even when the two race")
    void equalScoresResolveToTheEarlierArrival() throws Exception {
        String contestId = freshContest();
        int score = 500_000;

        runConcurrently(2, thread -> service.submitScore(contestId, "tied", score, null));

        Entry stored = entries.find(contestId, "tied").orElseThrow();
        assertEquals(score, stored.score());
        assertEquals(1, entryRows(contestId), "the second submission must not create a second row");

        // Whichever thread committed first holds the lower seq, and the conditional
        // upsert refuses an equal score with a higher seq — so the stored seq is the
        // lower of the two allocated. Allocation starts at 1, so the winner holds 1.
        assertEquals(1L, stored.seq(),
                "an equal score arriving later must not overwrite the earlier arrival");
    }

    @Test
    @DisplayName("the in-heap rank index still agrees with the database after a write storm")
    void rankIndexAgreesWithTheDatabaseAfterAStorm() throws Exception {
        String contestId = freshContest();
        int players = 120;
        var random = new Random(99117L);

        runConcurrently(players, index -> {
            String userId = "u" + index;
            for (int i = 0; i < 8; i++) {
                submitWithBackpressureRetry(contestId, userId, random.nextInt(5_000));
            }
        });

        // Read the authoritative rows back and rank them with the same comparator the
        // index is supposed to implement. The index is derived state; this is the test
        // that catches it drifting from its source of truth.
        List<Entry> stored = new ArrayList<>();
        for (int index = 0; index < players; index++) {
            entries.find(contestId, "u" + index).ifPresent(stored::add);
        }
        stored.sort(EntryOrdering.COMPARATOR);

        for (int i = 0; i < stored.size(); i++) {
            Entry entry = stored.get(i);
            var reported = service.getMyRank(contestId, entry.userId());
            assertEquals(i + 1, reported.rank(),
                    "index and database disagree on the rank of " + entry.userId());
            assertEquals(entry.score(), reported.score(),
                    "index and database disagree on the score of " + entry.userId());
        }

        assertEquals(stored.size(), service.submitterCount(contestId));
    }

    @Test
    @DisplayName("a submission rejected mid-storm leaves no partial row")
    void rejectedSubmissionsLeaveNothingBehind() throws Exception {
        String contestId = freshContest();

        runConcurrently(20, thread -> {
            // Half the threads send an out-of-range score, which must be refused at the
            // gate before anything durable happens.
            int score = thread % 2 == 0 ? 1_000 : Entry.MAX_SCORE + 1;
            try {
                submitWithBackpressureRetry(contestId, "u" + thread, score);
            } catch (RuntimeException expected) {
                // asserted below by absence of a row
            }
        });

        for (int thread = 0; thread < 20; thread++) {
            boolean present = entries.find(contestId, "u" + thread).isPresent();
            if (thread % 2 == 0) {
                assertTrue(present, "a valid submission must have been stored");
            } else {
                assertFalse(present, "an invalid submission must leave no row");
            }
        }
        assertEquals(10, entryRows(contestId));
    }

    // ------------------------------------------------------------------ helpers

    /**
     * Runs {@code body} on {@code threads} virtual threads, all released at once, and
     * rethrows the first failure on the calling thread so a broken invariant surfaces
     * as a test failure rather than a swallowed stack trace.
     */
    private void runConcurrently(int threads, ThrowingIntConsumer body) throws Exception {
        var start = new CountDownLatch(1);
        var done = new CountDownLatch(threads);
        var failure = new AtomicReference<Throwable>();

        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < threads; i++) {
                int index = i;
                pool.submit(() -> {
                    try {
                        start.await();
                        body.accept(index);
                    } catch (Throwable t) {
                        failure.compareAndSet(null, t);
                    } finally {
                        done.countDown();
                    }
                });
            }
            start.countDown();
            assertTrue(done.await(120, TimeUnit.SECONDS), "concurrent work did not finish in time");
        }

        Throwable thrown = failure.get();
        if (thrown != null) {
            throw new AssertionError("a worker thread failed: " + thrown, thrown);
        }
    }

    @FunctionalInterface
    private interface ThrowingIntConsumer {
        void accept(int index) throws Exception;
    }

    private String freshContest() {
        String id = "concurrent-" + CONTEST_IDS.incrementAndGet();
        Instant now = clock.now();
        service.createContest(id, "Concurrency", now.minusSeconds(1), now.plusSeconds(3_600), 5);
        return id;
    }

    private int entryRows(String contestId) {
        return db.withConnection(connection -> {
            try (var statement = connection.prepareStatement(
                    "SELECT count(*) FROM contest_entry WHERE contest_id = ?")) {
                statement.setString(1, contestId);
                try (var rs = statement.executeQuery()) {
                    rs.next();
                    return rs.getInt(1);
                }
            }
        });
    }
}
