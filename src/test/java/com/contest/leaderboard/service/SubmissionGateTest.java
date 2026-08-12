package com.contest.leaderboard.service;

import com.contest.leaderboard.exception.LeaderboardException;
import com.contest.leaderboard.exception.RejectionReason;
import com.contest.leaderboard.model.Contest;
import com.contest.leaderboard.model.ContestPhase;
import com.contest.leaderboard.model.Entry;
import com.contest.leaderboard.util.MonotonicClock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The gate is the only place a submission can be turned away before it reaches the
 * database, so these tests pin down both directions: what must be refused, and —
 * more importantly — what must NOT be (see {@link #futureAttemptTimeIsClampedNotRejected()}).
 *
 * <p>"Now" is never faked. The clock is real and monotonic, so every contest window
 * below is built relative to {@code clock.now()} with margins measured in whole
 * seconds; the gate re-reads the clock microseconds later and must land in the same
 * phase.
 */
class SubmissionGateTest {

    private static final String CONTEST_ID = "c1";
    private static final String USER_ID = "u1";
    private static final int GRACE_SECONDS = 30;
    private static final long SEQ = 4242L;

    private final MonotonicClock clock = new MonotonicClock();
    private final SubmissionGate gate = new SubmissionGate(clock);

    // ---------------------------------------------------------------- happy path

    @Test
    @DisplayName("an in-window submission is admitted and carries the seq it was given")
    void admitsInWindowSubmission() {
        Contest contest = running();
        Instant attemptTime = clock.now();

        SubmissionGate.Stamped stamped =
                gate.admit(contest, USER_ID, 990, attemptTime, SEQ);

        assertEquals(CONTEST_ID, stamped.contestId());
        assertEquals(USER_ID, stamped.userId());
        assertEquals(990, stamped.score());
        // seq is the tie-break key; the gate must pass it through untouched.
        assertEquals(SEQ, stamped.seq());
        assertEquals(attemptTime, stamped.effectiveAttemptTime());
    }

    @Test
    @DisplayName("submittedAt is stamped by the server clock, not supplied by the caller")
    void stampsSubmittedAtFromTheServerClock() {
        Contest contest = running();

        Instant before = clock.now();
        SubmissionGate.Stamped stamped = gate.admit(contest, USER_ID, 1, null, SEQ);
        Instant after = clock.now();

        assertFalse(stamped.submittedAt().isBefore(before), "stamp predates the call");
        assertFalse(stamped.submittedAt().isAfter(after), "stamp postdates the call");
    }

    // ------------------------------------------------------------------ validation

    @ParameterizedTest(name = "score {0} is rejected")
    @ValueSource(ints = {-1, Integer.MIN_VALUE, Entry.MAX_SCORE + 1, Integer.MAX_VALUE})
    void scoreOutsideRangeIsInvalid(int score) {
        Contest contest = running();

        LeaderboardException e = assertThrows(LeaderboardException.class,
                () -> gate.admit(contest, USER_ID, score, null, SEQ));

        assertSame(RejectionReason.INVALID_SUBMISSION, e.reason());
    }

    @ParameterizedTest(name = "score {0} is accepted")
    @ValueSource(ints = {Entry.MIN_SCORE, 1, Entry.MAX_SCORE})
    void boundaryScoresAreValid(int score) {
        SubmissionGate.Stamped stamped = gate.admit(running(), USER_ID, score, null, SEQ);

        assertEquals(score, stamped.score());
    }

    @ParameterizedTest(name = "userId [{0}] is rejected")
    @NullSource
    @ValueSource(strings = {"", " ", "   ", "\t\n"})
    void blankOrNullUserIdIsInvalid(String userId) {
        Contest contest = running();

        LeaderboardException e = assertThrows(LeaderboardException.class,
                () -> gate.admit(contest, userId, 100, null, SEQ));

        assertSame(RejectionReason.INVALID_SUBMISSION, e.reason());
    }

    @Test
    @DisplayName("a userId longer than 128 characters is rejected")
    void overLongUserIdIsInvalid() {
        Contest contest = running();
        String tooLong = "u".repeat(129);

        LeaderboardException e = assertThrows(LeaderboardException.class,
                () -> gate.admit(contest, tooLong, 100, null, SEQ));

        assertSame(RejectionReason.INVALID_SUBMISSION, e.reason());
    }

    @Test
    @DisplayName("a userId of exactly 128 characters is accepted")
    void userIdAtMaxLengthIsValid() {
        String atLimit = "u".repeat(128);

        SubmissionGate.Stamped stamped = gate.admit(running(), atLimit, 100, null, SEQ);

        assertEquals(atLimit, stamped.userId());
    }

    // --------------------------------------------------------------- attemptTime

    @Test
    @DisplayName("a null attemptTime falls back to the server stamp")
    void nullAttemptTimeDefaultsToTheServerStamp() {
        SubmissionGate.Stamped stamped = gate.admit(running(), USER_ID, 500, null, SEQ);

        assertEquals(stamped.submittedAt(), stamped.effectiveAttemptTime());
    }

    /**
     * ARCHITECTURE-REVIEW F7 — the single most important case in this file.
     *
     * <p>A phone whose clock runs an hour fast is ordinary, not fraud. The original
     * design rejected any attemptTime ahead of the server stamp; because a device
     * clock does not spontaneously correct itself mid-contest, that rule would
     * discard EVERY submission that player makes for the whole contest, with no
     * recovery path they could discover or act on. Clamping to
     * {@code min(attemptTime, submittedAt)} gives the same protection — the clamped
     * value can never exceed server receipt time, so a fast clock cannot buy
     * eligibility — with no false rejections.
     *
     * <p>The window here ends only seconds ahead, so an unclamped hour-fast
     * attemptTime would land past endsAt and be refused: the assertion below fails
     * loudly if the clamp is ever removed.
     */
    @Test
    @DisplayName("F7: a wildly fast client clock is clamped to submittedAt and ADMITTED")
    void futureAttemptTimeIsClampedNotRejected() {
        Instant now = clock.now();
        Contest contest = contest(now.minusSeconds(60), now.plusSeconds(5), false);
        Instant fastClockAttempt = now.plusSeconds(3600);

        SubmissionGate.Stamped stamped =
                gate.admit(contest, USER_ID, 777, fastClockAttempt, SEQ);

        assertEquals(stamped.submittedAt(), stamped.effectiveAttemptTime());
        assertFalse(stamped.effectiveAttemptTime().isAfter(contest.endsAt()),
                "clamped attempt must sit inside the window");
    }

    @Test
    @DisplayName("clamping still denies a fast clock any eligibility it has not earned")
    void clampedFastClockCannotBuyEligibilityAfterTheEnd() {
        // In GRACE the contest is already over. Clamping pulls the fake future time
        // back to receipt time, which is past endsAt — so the free pass is refused
        // even though the same clamp rescued the player above.
        Contest contest = inGrace();

        LeaderboardException e = assertThrows(LeaderboardException.class,
                () -> gate.admit(contest, USER_ID, 100, clock.now().plusSeconds(3600), SEQ));

        assertSame(RejectionReason.CONTEST_CLOSED, e.reason());
    }

    @Test
    @DisplayName("an attemptTime in the past is preserved exactly")
    void pastAttemptTimeIsPreserved() {
        Contest contest = running();
        Instant earlier = clock.now().minusSeconds(30);

        SubmissionGate.Stamped stamped = gate.admit(contest, USER_ID, 100, earlier, SEQ);

        assertEquals(earlier, stamped.effectiveAttemptTime());
    }

    // -------------------------------------------------------------------- phases

    @Test
    @DisplayName("a contest that has not started yet rejects with CONTEST_NOT_STARTED")
    void notStartedYet() {
        Instant now = clock.now();
        Contest contest = contest(now.plusSeconds(60), now.plusSeconds(120), false);

        LeaderboardException e = assertThrows(LeaderboardException.class,
                () -> gate.admit(contest, USER_ID, 100, null, SEQ));

        assertSame(RejectionReason.CONTEST_NOT_STARTED, e.reason());
    }

    @Test
    @DisplayName("a finalised contest rejects even inside its own window")
    void finalisedContestIsClosed() {
        // finalised is the one durable phase: it outranks whatever the clock says.
        Instant now = clock.now();
        Contest contest = contest(now.minusSeconds(60), now.plusSeconds(60), true);

        LeaderboardException e = assertThrows(LeaderboardException.class,
                () -> gate.admit(contest, USER_ID, 100, null, SEQ));

        assertSame(RejectionReason.CONTEST_CLOSED, e.reason());
    }

    @Test
    @DisplayName("during GRACE an attempt made before endsAt is still admitted")
    void graceAdmitsAttemptBeforeTheEnd() {
        Contest contest = inGrace();
        Instant inTime = contest.endsAt().minusSeconds(10);

        SubmissionGate.Stamped stamped = gate.admit(contest, USER_ID, 100, inTime, SEQ);

        // The grace window exists so a slow network cannot cost an honest player an
        // in-time attempt; the stamp is late, the attempt is not.
        assertEquals(inTime, stamped.effectiveAttemptTime());
        assertFalse(stamped.submittedAt().isBefore(contest.endsAt()));
    }

    @Test
    @DisplayName("during GRACE an attempt made exactly at endsAt is admitted")
    void graceAdmitsAttemptExactlyAtTheEnd() {
        Contest contest = inGrace();

        SubmissionGate.Stamped stamped =
                gate.admit(contest, USER_ID, 100, contest.endsAt(), SEQ);

        // endsAt is inclusive — the boundary belongs to the player.
        assertEquals(contest.endsAt(), stamped.effectiveAttemptTime());
    }

    @Test
    @DisplayName("during GRACE an attempt made after endsAt is CONTEST_CLOSED")
    void graceRejectsAttemptAfterTheEnd() {
        Contest contest = inGrace();
        Instant tooLate = contest.endsAt().plusMillis(1);

        LeaderboardException e = assertThrows(LeaderboardException.class,
                () -> gate.admit(contest, USER_ID, 100, tooLate, SEQ));

        // Grace lets a late request in; it does not extend the contest itself.
        assertSame(RejectionReason.CONTEST_CLOSED, e.reason());
    }

    @Test
    @DisplayName("past the grace window everything is CONTEST_CLOSED")
    void pastGraceEverythingIsClosed() {
        Instant now = clock.now();
        Contest contest = contest(now.minusSeconds(120), now.minusSeconds(60), false);
        Instant squarelyInWindow = contest.endsAt().minusSeconds(10);

        LeaderboardException e = assertThrows(LeaderboardException.class,
                () -> gate.admit(contest, USER_ID, 100, squarelyInWindow, SEQ));

        // FINALISING: the phase check runs before eligibility, so even a perfectly
        // timed attempt is refused once the arrival cutoff has passed.
        assertSame(RejectionReason.CONTEST_CLOSED, e.reason());
    }

    // ------------------------------------------------------------------- fixtures

    private Contest running() {
        Instant now = clock.now();
        return contest(now.minusSeconds(60), now.plusSeconds(60), false);
    }

    /** Over, but still inside the arrival window: phaseAt(now) == GRACE. */
    private Contest inGrace() {
        Instant now = clock.now();
        return contest(now.minusSeconds(60), now.minusSeconds(1), false);
    }

    private static Contest contest(Instant startsAt, Instant endsAt, boolean finalised) {
        return new Contest(CONTEST_ID, "Friday Quiz", startsAt, endsAt, GRACE_SECONDS,
                finalised, finalised ? endsAt : null);
    }
}
