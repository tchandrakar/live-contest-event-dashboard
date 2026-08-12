package com.contest.leaderboard.integration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.contest.leaderboard.model.Entry;
import com.contest.leaderboard.exception.LeaderboardException;
import com.contest.leaderboard.model.RankIndex;
import com.contest.leaderboard.model.RankedEntry;
import com.contest.leaderboard.exception.RejectionReason;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Delivery is at-least-once, so submissions arrive duplicated and out of order, and the
 * standings must not care.
 *
 * <p><b>This is why the system has no dedupe table, no idempotency key and no submission
 * history (ARCHITECTURE.md D3).</b> The conditional upsert's {@code WHERE} clause makes
 * every non-improvement a no-op: a re-delivered request loses to the row its own first
 * delivery already wrote, because at equal score the stored entry holds the lower
 * {@code seq}. Idempotency is therefore a property of the write itself rather than
 * something bolted on top of it — there is no state to consult, nothing to expire, and
 * no window in which a retry behaves differently from the original.
 *
 * <p>The same predicate also settles ordering: because the comparison is against what is
 * stored rather than against arrival position, a late-arriving worse score cannot
 * overwrite a better one. Duplicate-tolerance and order-tolerance are not two mechanisms
 * here, they are one.
 *
 * <p>These tests assert on {@code contest_entry} directly rather than through
 * {@code getLeaderboard}: the top-N cache is only invalidated on an applied write, so a
 * read through it would report "nothing changed" even if a replay had in fact changed
 * something. Checking the table is the only way for the assertion to be able to fail.
 */
final class IdempotencyAndOrderingIT extends PostgresIntegrationTest {

    /** Every test gets its own contest, so no test can inherit another's index or seq counter. */
    private static final AtomicInteger CONTEST_IDS = new AtomicInteger();

    private record Submission(String userId, int score) {
    }

    @Test
    @DisplayName("five identical submissions leave one row, one score and one rank")
    void duplicateSubmissionsCollapseToOneRow() {
        String contestId = freshContest();

        sub(contestId, "u1", 750);
        Entry first = storedEntry(contestId, "u1");
        RankedEntry rankAfterFirst = service.getMyRank(contestId, "u1");

        for (int redelivery = 0; redelivery < 4; redelivery++) {
            sub(contestId, "u1", 750);
        }

        assertEquals(1, entryRows(contestId, "u1"),
                "at-least-once delivery must not multiply rows: one player, one row");

        Entry after = storedEntry(contestId, "u1");
        assertEquals(750, after.score());
        // Comparing the whole record, not just the score: an identical re-delivery must
        // not even rewrite the row with the same values. Equal score plus a higher seq
        // fails the upsert predicate, so submitted_at and seq are the first delivery's.
        assertEquals(first, after, "a re-delivered submission loses the tie-break to its own original");
        assertEquals(rankAfterFirst, service.getMyRank(contestId, "u1"), "rank must not move");
        assertEquals(1, service.submitterCount(contestId));

        // The four rejected duplicates each burned a sequence number before the upsert
        // declined them. Gaps in seq are harmless by design — only the order matters —
        // and this next player proves the counter moved without the board moving.
        sub(contestId, "u2", 100);
        assertTrue(storedEntry(contestId, "u2").seq() > first.seq() + 3,
                "duplicates consume sequence numbers even though they change nothing");
    }

    @Test
    @DisplayName("a lower score arriving after a higher one is discarded")
    void lowerScoreArrivingLaterDoesNotOverwrite() {
        String contestId = freshContest();

        sub(contestId, "u1", 900);
        Entry best = storedEntry(contestId, "u1");
        sub(contestId, "u1", 100);

        // The classic out-of-order case: a retry of an earlier, worse attempt overtakes
        // the better one in flight. The predicate compares against the stored row, so
        // arrival position is irrelevant.
        assertEquals(best, storedEntry(contestId, "u1"), "the worse late arrival must change nothing");
        assertEquals(1, entryRows(contestId, "u1"));
        assertEquals(List.of(new RankedEntry("u1", 900, 1)), entries.findTopLive(contestId, 10));
        assertEquals(new RankedEntry("u1", 900, 1), service.getMyRank(contestId, "u1"));
    }

    @Test
    @DisplayName("a higher score arriving after a lower one does overwrite")
    void higherScoreArrivingLaterOverwrites() {
        String contestId = freshContest();

        sub(contestId, "u1", 100);
        Entry weak = storedEntry(contestId, "u1");
        sub(contestId, "u1", 900);

        Entry after = storedEntry(contestId, "u1");
        assertEquals(900, after.score(), "an improvement must be applied");
        assertTrue(after.seq() > weak.seq(), "the applied write carries its own, later seq");
        assertEquals(1, entryRows(contestId, "u1"), "an improvement updates the row, it does not add one");
        assertEquals(new RankedEntry("u1", 900, 1), service.getMyRank(contestId, "u1"));
    }

    @Test
    @DisplayName("an equal score arriving later keeps the first arrival's seq")
    void equalScoreArrivingLaterDoesNotOverwrite() {
        String contestId = freshContest();

        sub(contestId, "u1", 500);
        Entry first = storedEntry(contestId, "u1");
        sub(contestId, "u1", 500);

        // Equality is decided by seq, and the stored seq is lower, so the earlier arrival
        // wins. This is what makes the rule stable: reaching a score first is worth
        // something, and a replay can never take it away.
        assertEquals(first.seq(), storedEntry(contestId, "u1").seq(),
                "the earlier arrival wins the tie-break, so the stored seq is still the first one");
        assertEquals(first.submittedAt(), storedEntry(contestId, "u1").submittedAt());

        // And the tie-break the row keeps is the one the board shows: u2 ties u1's score
        // later, so u2 ranks behind.
        sub(contestId, "u2", 500);
        assertEquals(
                List.of(new RankedEntry("u1", 500, 1), new RankedEntry("u2", 500, 2)),
                entries.findTopLive(contestId, 10),
                "at equal score the player who got there first ranks ahead");
    }

    @Test
    @DisplayName("a shuffled arrival order converges on the maximum")
    void shuffledArrivalOrderConvergesOnTheMaximum() {
        String contestId = freshContest();
        // A duplicated maximum is in here on purpose: the second 999 must be absorbed
        // wherever the shuffle puts it, including immediately after the first.
        List<Integer> attempts = List.of(120, 40, 999, 7, 640, 999, 3, 875);
        int best = attempts.stream().mapToInt(Integer::intValue).max().orElseThrow();

        // Fixed seed: a failure has to be reproducible, and "it passed on the last run"
        // is not a property this test is allowed to have.
        Random rng = new Random(20260812L);
        for (int trial = 0; trial < 6; trial++) {
            String userId = "shuffled-" + trial;
            List<Integer> order = new ArrayList<>(attempts);
            Collections.shuffle(order, rng);
            for (int score : order) {
                sub(contestId, userId, score);
            }

            assertEquals(best, storedEntry(contestId, userId).score(),
                    "final state must be the maximum whatever order it arrived in, was " + order);
            assertEquals(1, entryRows(contestId, userId));
            assertEquals(best, service.getMyRank(contestId, userId).score());
        }

        // Six players, all on the maximum, so the whole board is decided by the tie-break:
        // ranks must still be 1..6 with no duplicates and no gaps.
        List<RankedEntry> board = entries.findTopLive(contestId, 10);
        assertEquals(6, board.size());
        assertEquals(List.of(1, 2, 3, 4, 5, 6), board.stream().map(RankedEntry::rank).toList());
        assertTrue(board.stream().allMatch(r -> r.score() == best), "every player converged on " + best);
        assertEquals(6, service.submitterCount(contestId));

        // The in-heap index and the table have to agree; they are updated by different
        // code on different sides of the commit.
        RankIndex index = runtimes.forContest(contestId).rankIndex();
        for (RankedEntry ranked : board) {
            Entry stored = storedEntry(contestId, ranked.userId());
            assertEquals(new RankIndex.Placement(stored.score(), stored.seq()),
                    index.placementOf(ranked.userId()).orElseThrow(),
                    "index and table disagree for " + ranked.userId());
        }
    }

    @Test
    @DisplayName("replaying the entire batch changes nothing")
    void replayingTheWholeBatchIsANoOp() {
        String contestId = freshContest();
        List<Submission> batch = List.of(
                new Submission("alice", 410), new Submission("bob", 980),
                new Submission("carol", 55), new Submission("alice", 730),
                new Submission("dave", 730), new Submission("bob", 120),
                new Submission("erin", 640), new Submission("carol", 640),
                new Submission("alice", 200), new Submission("frank", 0),
                new Submission("dave", 731), new Submission("erin", 12),
                new Submission("bob", 980), new Submission("grace", 875),
                new Submission("frank", 875), new Submission("carol", 640));

        for (Submission s : batch) {
            sub(contestId, s.userId(), s.score());
        }

        List<String> players = batch.stream().map(Submission::userId).distinct().toList();
        List<RankedEntry> board = entries.findTopLive(contestId, 100);
        Map<String, Entry> state = snapshot(contestId, players);
        int rows = entryRows(contestId);
        int submitters = service.submitterCount(contestId);

        // Replay once in the original order, and once in a different one: at-least-once
        // delivery promises neither exactly-once nor order, so both have to be no-ops.
        for (Submission s : batch) {
            sub(contestId, s.userId(), s.score());
        }
        List<Submission> reshuffled = new ArrayList<>(batch);
        Collections.shuffle(reshuffled, new Random(7L));
        for (Submission s : reshuffled) {
            sub(contestId, s.userId(), s.score());
        }

        // RankedEntry is a record, so this compares userId, score and rank component by
        // component down the whole board — identical, not merely equivalent.
        assertEquals(board, entries.findTopLive(contestId, 100), "the board must survive a full replay unchanged");
        // Stronger than the board: every stored row, including seq and submitted_at, so a
        // replay that rewrote a row with the same score would still be caught.
        assertEquals(state, snapshot(contestId, players), "no row may be rewritten by a replay");
        assertEquals(rows, entryRows(contestId), "a replay must not insert rows");
        assertEquals(submitters, service.submitterCount(contestId));
    }

    @Test
    @DisplayName("a replay arriving after the contest is final is rejected, not absorbed")
    void replayAfterFinalisationIsRejected() {
        String contestId = freshContest();
        sub(contestId, "u1", 700);
        Entry before = storedEntry(contestId, "u1");

        closeSubmissionWindow(contestId);
        assertTrue(service.finaliseIfDue(contestId), "test setup: the contest should finalise");

        // Absorbing a duplicate silently is right while the contest is open and wrong once
        // it is closed: after finalisation the standings are published, so a late write has
        // to be an audible failure rather than a no-op that looks like success.
        LeaderboardException replay = assertThrows(LeaderboardException.class,
                () -> sub(contestId, "u1", 700));
        assertEquals(RejectionReason.CONTEST_CLOSED, replay.reason());

        LeaderboardException improvement = assertThrows(LeaderboardException.class,
                () -> sub(contestId, "u1", 9_000));
        assertEquals(RejectionReason.CONTEST_CLOSED, improvement.reason(),
                "closed is closed: even a better score is refused once the standings are final");

        assertEquals(before, storedEntry(contestId, "u1"), "a rejected write must leave the row untouched");
        assertEquals(new RankedEntry("u1", 700, 1), entries.findFinal(contestId, "u1").orElseThrow());
    }

    @Test
    @DisplayName("a rejected retry leaves the stored entry untouched")
    void rejectedRetryLeavesTheStoredEntryUntouched() {
        String contestId = freshContest();
        sub(contestId, "u1", 600);
        Entry before = storedEntry(contestId, "u1");

        LeaderboardException invalid = assertThrows(LeaderboardException.class,
                () -> service.submitScore(contestId, "u1", Entry.MAX_SCORE + 1, null));
        assertEquals(RejectionReason.INVALID_SUBMISSION, invalid.reason());

        // A malformed retry is rejected before the upsert runs, so it cannot corrupt the
        // entry its well-formed original wrote.
        assertEquals(before, storedEntry(contestId, "u1"));
        assertEquals(1, entryRows(contestId, "u1"));

        LeaderboardException unknown = assertThrows(LeaderboardException.class,
                () -> sub("absent-" + contestId, "u1", 600));
        assertEquals(RejectionReason.CONTEST_NOT_FOUND, unknown.reason(),
                "a retry aimed at a contest that does not exist is an error, not a no-op");
    }

    // --- helpers ------------------------------------------------------------
    // Deliberately distinct names from anything the base class exposes, so a helper
    // added there later cannot be accidentally overridden from here.

    private String freshContest() {
        String contestId = "idem-" + CONTEST_IDS.incrementAndGet() + "-" + Long.toHexString(System.nanoTime());
        Instant now = clock.now();
        service.createContest(contestId, "Idempotency " + contestId,
                now.minusSeconds(300), now.plusSeconds(3_600), 5);
        return contestId;
    }

    /** attemptTime null: the gate clamps it to receipt time, keeping every submission in-window. */
    private void sub(String contestId, String userId, int score) {
        service.submitScore(contestId, userId, score, null);
    }

    private Entry storedEntry(String contestId, String userId) {
        return entries.find(contestId, userId)
                .orElseThrow(() -> new AssertionError("no entry for " + userId + " in " + contestId));
    }

    private Map<String, Entry> snapshot(String contestId, List<String> players) {
        Map<String, Entry> state = new LinkedHashMap<>();
        for (String userId : players) {
            state.put(userId, storedEntry(contestId, userId));
        }
        return state;
    }

    private int entryRows(String contestId, String userId) {
        return count("SELECT count(*) FROM contest_entry WHERE contest_id = ? AND user_id = ?",
                contestId, userId);
    }

    private int entryRows(String contestId) {
        return count("SELECT count(*) FROM contest_entry WHERE contest_id = ?", contestId);
    }

    private int count(String sql, String... args) {
        return db.withConnection(c -> {
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                for (int i = 0; i < args.length; i++) {
                    ps.setString(i + 1, args[i]);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return rs.getInt(1);
                }
            }
        });
    }

    /**
     * Drags the contest window into the past so finalisation is due now. Rewriting the row
     * is the only way to get there without sleeping through a real grace window, and the
     * phase is derived from these columns at read time, so this is a legitimate way to age
     * a contest rather than a way to fake its state.
     */
    private void closeSubmissionWindow(String contestId) {
        Instant now = clock.now();
        int updated = db.withConnection(c -> {
            try (PreparedStatement ps = c.prepareStatement("""
                    UPDATE contest
                       SET starts_at = ?, ends_at = ?, grace_window_seconds = 0
                     WHERE contest_id = ?""")) {
                ps.setObject(1, OffsetDateTime.ofInstant(now.minusSeconds(600), ZoneOffset.UTC));
                ps.setObject(2, OffsetDateTime.ofInstant(now.minusSeconds(10), ZoneOffset.UTC));
                ps.setString(3, contestId);
                return ps.executeUpdate();
            }
        });
        assertEquals(1, updated, "test setup: contest '" + contestId + "' should exist");
    }
}
