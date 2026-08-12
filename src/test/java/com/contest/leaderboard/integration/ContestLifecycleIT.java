package com.contest.leaderboard.integration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.contest.leaderboard.model.Contest;
import com.contest.leaderboard.model.ContestPhase;
import com.contest.leaderboard.exception.LeaderboardException;
import com.contest.leaderboard.model.RankedEntry;
import com.contest.leaderboard.exception.RejectionReason;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The lifecycle end to end, against a real Postgres: who is allowed to write, when
 * the door shuts, and what the frozen standings look like afterwards.
 *
 * <p>These are integration tests rather than unit tests because the two guarantees
 * under test are database facts, not Java facts. The freeze is a {@code FOR SHARE} /
 * {@code FOR UPDATE} barrier on the contest row (ARCHITECTURE-REVIEW.md F3), so a
 * mocked repository would assert nothing about it; and the final standings come from
 * one {@code INSERT ... SELECT ROW_NUMBER()}, so "ranks are 1..n with no gaps" is a
 * claim about SQL. Both are tested by observing the tables.
 *
 * <p>Where a test needs a contest that is already past its grace window it moves the
 * contest's <em>window</em> into the past with {@link #ageOutOfGrace} rather than
 * sleeping through a real one. Only the window moves; {@code phase} is left as
 * {@code 'OPEN'}, so finalisation still has to notice and do its own work. The one
 * place real time is used is the grace-window test itself, because the rule being
 * tested is precisely about the relationship between the clock and the two
 * timestamps.
 */
class ContestLifecycleIT extends PostgresIntegrationTest {

    /** Contest ids are unique per test, so nothing depends on how the base class cleans up. */
    private static final AtomicInteger SEQUENCE = new AtomicInteger();

    // ------------------------------------------------------------------ the freeze

    @Test
    @DisplayName("a submission before the contest opens is CONTEST_NOT_STARTED")
    void submissionBeforeTheStartIsRejected() {
        Instant now = clock.now();
        String id = freshId("scheduled");
        service.createContest(id, "Not yet", now.plusSeconds(60), now.plusSeconds(600), 5);

        var rejected = assertThrows(LeaderboardException.class,
                () -> service.submitScore(id, "u1", 100, null));
        assertEquals(RejectionReason.CONTEST_NOT_STARTED, rejected.reason());
        assertTrue(entries.find(id, "u1").isEmpty(), "a rejected submission leaves no row");
    }

    @Test
    @DisplayName("a submission inside the window is accepted and durable before we answer")
    void submissionInsideTheWindowSucceeds() {
        Contest contest = runningContest();
        String id = contest.contestId();

        service.submitScore(id, "u1", 900, null);

        // Read back through a separate connection: submitScore returns void, and the
        // contract is that the row is already committed when it does.
        assertEquals(900, entries.find(id, "u1").orElseThrow().score());
        assertEquals(new RankedEntry("u1", 900, 1), service.getMyRank(id, "u1"));
        assertEquals(1, service.submitterCount(id));
    }

    @Test
    @DisplayName("grace keeps an in-time attempt and refuses one made after the buzzer")
    void graceWindowSeparatesAttemptTimeFromArrivalTime() {
        // Ended two seconds ago, five seconds of grace: the contest is over but the
        // door is still open for attempts that were already in flight.
        Contest contest = contestInGrace(2, 5);
        String id = contest.contestId();
        assertEquals(ContestPhase.GRACE, contest.phaseAt(clock.now()));

        // Made before the end, delivered after it: kept. This is the whole reason the
        // grace window exists — a slow network must never cost an honest player an
        // in-time attempt.
        service.submitScore(id, "intime", 700, contest.endsAt().minusSeconds(1));
        assertEquals(700, entries.find(id, "intime").orElseThrow().score());

        // Made after the end, delivered inside the grace window: refused. The window
        // is extra time for delivery, not extra time to play.
        var late = assertThrows(LeaderboardException.class,
                () -> service.submitScore(id, "late", 999, contest.endsAt().plusSeconds(1)));
        assertEquals(RejectionReason.CONTEST_CLOSED, late.reason());

        // No attemptTime means "attempted on arrival", and arrival is after the end,
        // so omitting it cannot be used to sneak in — it is not silently backdated.
        var undated = assertThrows(LeaderboardException.class,
                () -> service.submitScore(id, "undated", 999, null));
        assertEquals(RejectionReason.CONTEST_CLOSED, undated.reason());

        assertTrue(entries.find(id, "late").isEmpty());
        assertTrue(entries.find(id, "undated").isEmpty());
        assertEquals(1, service.submitterCount(id));
    }

    @Test
    @DisplayName("past the grace window even an in-time attempt is CONTEST_CLOSED")
    void pastTheGraceWindowEverythingIsRejected() {
        Instant endsAt = clock.now().minusSeconds(60);
        String id = freshId("expired");
        service.createContest(id, "Expired", endsAt.minusSeconds(600), endsAt, 5);

        // The stored phase is still 'OPEN' — nothing has finalised this contest yet.
        // The cutoff holds anyway because it is derived from the clock, so a contest
        // whose finaliser has not run yet is still shut (F3).
        var rejected = assertThrows(LeaderboardException.class,
                () -> service.submitScore(id, "u1", 500, endsAt.minusSeconds(30)));
        assertEquals(RejectionReason.CONTEST_CLOSED, rejected.reason());
        assertFalse(service.getContest(id).finalised());
        assertTrue(entries.find(id, "u1").isEmpty());
    }

    // ----------------------------------------------------------- the finalisation barrier

    @Test
    @DisplayName("finaliseIfDue waits for the grace window, then runs exactly once")
    void finalisationIsDueOnlyAfterGraceAndHappensOnce() {
        Contest contest = contestInGrace(1, 30);
        String id = contest.contestId();
        service.submitScore(id, "u1", 500, contest.endsAt().minusSeconds(1));

        assertFalse(service.finaliseIfDue(id), "still inside the grace window");
        assertFalse(service.getContest(id).finalised());

        ageOutOfGrace(id);

        assertTrue(service.finaliseIfDue(id), "past the grace window this call does the work");
        // The second caller blocks on the first one's FOR UPDATE and then sees its
        // commit. Finalising twice is not an error, it is simply not its work — and
        // the DO NOTHING on contest_result means it cannot double-write either.
        assertFalse(service.finaliseIfDue(id), "the second call finds it already FINAL");

        Contest finalised = service.getContest(id);
        assertTrue(finalised.finalised());
        assertNotNull(finalised.finalisedAt());
        assertEquals(ContestPhase.FINAL, finalised.phaseAt(clock.now()));
        assertEquals(1, entries.countFinal(id));
    }

    @Test
    @DisplayName("final standings are one row per submitter, ranked 1..n, in the live order")
    void finalStandingsMatchTheLiveBoard() {
        Contest contest = contestInGrace(1, 30);
        String id = contest.contestId();
        Instant attempt = contest.endsAt().minusSeconds(1);

        service.submitScore(id, "alice", 900, attempt);
        // A three-way tie on 750: the order between them is decided by seq, which is
        // submission order here, and never by wall-clock submitted_at (F11, F12).
        service.submitScore(id, "bob", 750, attempt);
        service.submitScore(id, "carol", 750, attempt);
        service.submitScore(id, "dan", 750, attempt);
        service.submitScore(id, "erin", 10, attempt);
        // Not an improvement: absorbed silently, and it must not produce a second row
        // for alice in the standings.
        service.submitScore(id, "alice", 100, attempt);

        // Captured while the contest is still live — this is what players were looking
        // at in the last second, and it is what the frozen result has to agree with.
        List<RankedEntry> live = service.getLeaderboard(id, 20);
        assertEquals(List.of("alice", "bob", "carol", "dan", "erin"),
                live.stream().map(RankedEntry::userId).toList());

        ageOutOfGrace(id);
        assertTrue(service.finaliseIfDue(id));

        List<RankedEntry> stored = storedResults(id);
        assertEquals(5, stored.size(), "one row per submitter");
        assertEquals(5, stored.stream().map(RankedEntry::userId).distinct().count(), "no duplicates");
        assertEquals(List.of(1, 2, 3, 4, 5), stored.stream().map(RankedEntry::rank).toList(),
                "ranks are exactly 1..n with no gaps");
        // Same ORDER BY in the live query, the ROW_NUMBER() window and the index, so
        // freezing the board must not reshuffle it.
        assertEquals(live, stored);
        assertEquals(5, entries.countFinal(id));
    }

    @Test
    @DisplayName("after finalisation a submission is refused even by a process that never saw the contest")
    void finalisedContestRejectsSubmissionsWithARebuiltRuntime() {
        Contest contest = contestInGrace(1, 30);
        String id = contest.contestId();
        service.submitScore(id, "u1", 500, contest.endsAt().minusSeconds(1));
        ageOutOfGrace(id);
        assertTrue(service.finaliseIfDue(id));

        // Throw away every scrap of in-process state and let the next call rebuild the
        // runtime from the table, which is what a fresh replica or a restarted JVM
        // does. The freeze survives because it is a row lock on the contest row, not a
        // cached phase flag (ARCHITECTURE-REVIEW.md F3) — a process that has never seen
        // this contest is exactly as closed as the one that ran it.
        runtimes.evictAll();
        assertEquals(1, runtimes.forContest(id).rankIndex().submitterCount(),
                "the rebuilt index sees the stored entry");

        var rejected = assertThrows(LeaderboardException.class,
                () -> service.submitScore(id, "u2", 1_000_000, contest.endsAt().minusSeconds(1)));
        assertEquals(RejectionReason.CONTEST_CLOSED, rejected.reason());
        assertTrue(entries.find(id, "u2").isEmpty(), "nothing may be written past the barrier");
        assertEquals(1, entries.countFinal(id), "and the frozen standings are untouched");
    }

    @Test
    @DisplayName("once final, every read comes from contest_result")
    void finalisedReadsServeTheStoredRanks() {
        Contest contest = contestInGrace(1, 30);
        String id = contest.contestId();
        Instant attempt = contest.endsAt().minusSeconds(1);
        service.submitScore(id, "alice", 900, attempt);
        service.submitScore(id, "bob", 800, attempt);
        service.submitScore(id, "carol", 700, attempt);

        ageOutOfGrace(id);
        assertTrue(service.finaliseIfDue(id));
        // Finalisation already evicted the index; drop it again so nothing below can be
        // answered from heap. The stored ranks are read, never recomputed.
        runtimes.evictAll();

        List<RankedEntry> stored = storedResults(id);
        assertEquals(stored, service.getLeaderboard(id, 20));
        for (RankedEntry expected : stored) {
            assertEquals(expected, service.getMyRank(id, expected.userId()));
        }
        assertEquals(3, service.submitterCount(id));
    }

    @Test
    @DisplayName("recoverPendingFinalisations closes a contest that expired while nothing was running")
    void startupRecoveryFinalisesAnExpiredContest() {
        Contest contest = contestInGrace(1, 30);
        String id = contest.contestId();
        Instant attempt = contest.endsAt().minusSeconds(1);
        service.submitScore(id, "u1", 640, attempt);
        service.submitScore(id, "u2", 320, attempt);

        // The contest runs out with no scheduler ticking and no request arriving — the
        // state a crashed or restarted process leaves behind. Nothing traffic-driven can
        // close it, because the transition is driven by a timer, not by a poll (F3).
        ageOutOfGrace(id);
        assertFalse(service.getContest(id).finalised());
        assertTrue(storedResults(id).isEmpty());

        // Other tests may have left their own expired contests behind, so this asserts
        // "at least this one" rather than an exact count.
        assertTrue(service.recoverPendingFinalisations() >= 1);

        Contest recovered = service.getContest(id);
        assertTrue(recovered.finalised());
        assertNotNull(recovered.finalisedAt());
        assertEquals(ContestPhase.FINAL, recovered.phaseAt(clock.now()));
        assertEquals(List.of(new RankedEntry("u1", 640, 1), new RankedEntry("u2", 320, 2)),
                storedResults(id));

        // Recovery is idempotent: a second startup finds nothing left to do here.
        service.recoverPendingFinalisations();
        assertEquals(2, entries.countFinal(id));
    }

    // ----------------------------------------------------------------- absent players

    @Test
    @DisplayName("a player who never submitted has no rank, live or final")
    void nonSubmitterHasNoRank() {
        Contest contest = contestInGrace(1, 30);
        String id = contest.contestId();
        service.submitScore(id, "alice", 900, contest.endsAt().minusSeconds(1));

        // Rank is over submitters (F6): someone who never played is absent from the
        // board, not last on it. A player on score 0 would outrank them.
        var live = assertThrows(LeaderboardException.class, () -> service.getMyRank(id, "ghost"));
        assertEquals(RejectionReason.ENTRY_NOT_FOUND, live.reason());

        ageOutOfGrace(id);
        assertTrue(service.finaliseIfDue(id));

        var frozen = assertThrows(LeaderboardException.class, () -> service.getMyRank(id, "ghost"));
        assertEquals(RejectionReason.ENTRY_NOT_FOUND, frozen.reason());
        assertEquals(1, service.submitterCount(id));
    }

    @Test
    @DisplayName("a contest nobody entered returns an empty board, not an error")
    void emptyContestHasAnEmptyLeaderboard() {
        Contest contest = runningContest();
        String id = contest.contestId();

        assertEquals(List.of(), service.getLeaderboard(id, 10));
        assertEquals(0, service.submitterCount(id));

        ageOutOfGrace(id);
        assertTrue(service.finaliseIfDue(id), "a contest with no entries still finalises");

        assertEquals(List.of(), service.getLeaderboard(id, 10));
        assertEquals(0, entries.countFinal(id));
        assertEquals(0, service.submitterCount(id));
    }

    // ----------------------------------------------------------------------- fixtures

    private static String freshId(String label) {
        return label + "-" + SEQUENCE.incrementAndGet() + "-" + Long.toString(System.nanoTime(), 36);
    }

    /** A contest whose window is open right now. */
    private Contest runningContest() {
        Instant now = clock.now();
        return service.createContest(
                freshId("running"), "Running", now.minusSeconds(60), now.plusSeconds(600), 5);
    }

    /**
     * A contest that ended {@code endedSecondsAgo} ago and is still inside its grace
     * window, so it accepts attempts stamped before {@code endsAt} and nothing else.
     */
    private Contest contestInGrace(int endedSecondsAgo, int graceSeconds) {
        Instant endsAt = clock.now().minusSeconds(endedSecondsAgo);
        return service.createContest(
                freshId("grace"), "In grace", endsAt.minusSeconds(600), endsAt, graceSeconds);
    }

    /**
     * Drags a contest's window far into the past so it is due for finalisation, instead
     * of sleeping through a real grace window. Only {@code starts_at} and {@code ends_at}
     * move: {@code phase} stays {@code 'OPEN'} and {@code finalised_at} stays null, so
     * every finalisation path under test still has to do its own work and take its own
     * lock. Nothing caches the contest row, so the next read sees the new window.
     */
    private void ageOutOfGrace(String contestId) {
        Instant endsAt = clock.now().minusSeconds(600);
        db.inTransaction(c -> {
            try (var ps = c.prepareStatement(
                    "UPDATE contest SET starts_at = ?, ends_at = ? WHERE contest_id = ?")) {
                ps.setObject(1, utc(endsAt.minusSeconds(600)));
                ps.setObject(2, utc(endsAt));
                ps.setString(3, contestId);
                return ps.executeUpdate();
            }
        });
    }

    /**
     * The frozen standings straight out of {@code contest_result}, bypassing the service
     * entirely — the point of these assertions is what is <em>stored</em>, so reading it
     * back through the code under test would prove much less.
     */
    private List<RankedEntry> storedResults(String contestId) {
        return db.withConnection(c -> {
            try (var ps = c.prepareStatement("""
                    SELECT user_id, score, rank
                      FROM contest_result
                     WHERE contest_id = ?
                     ORDER BY rank ASC""")) {
                ps.setString(1, contestId);
                try (var rs = ps.executeQuery()) {
                    var out = new ArrayList<RankedEntry>();
                    while (rs.next()) {
                        out.add(new RankedEntry(rs.getString(1), rs.getInt(2), rs.getInt(3)));
                    }
                    return List.copyOf(out);
                }
            }
        });
    }

    private static OffsetDateTime utc(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
