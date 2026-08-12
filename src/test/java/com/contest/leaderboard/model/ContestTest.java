package com.contest.leaderboard.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Phase boundaries are inclusive/exclusive in a way that decides whether a player
 * who submits on the final second is accepted, so every boundary here is asserted
 * at the exact instant and one nanosecond either side rather than "somewhere in
 * the middle". Only FINAL is durable; everything else is a function of the clock
 * (ARCHITECTURE-REVIEW.md F5), which is why a finalised contest ignores time.
 */
class ContestTest {

    private static final Instant START = Instant.parse("2026-08-12T10:00:00Z");
    private static final Instant END = Instant.parse("2026-08-12T11:00:00Z");
    private static final int GRACE = 5;

    private static Contest open() {
        return new Contest("c1", "Friday Quiz", START, END, GRACE, false, null);
    }

    private static Contest finalised() {
        return new Contest("c1", "Friday Quiz", START, END, GRACE, true, END.plusSeconds(GRACE + 1));
    }

    // -------------------------------------------------------------- acceptingUntil

    @Test
    @DisplayName("acceptingUntil is endsAt plus the grace window")
    void acceptingUntilIsEndsAtPlusGrace() {
        assertEquals(END.plusSeconds(GRACE), open().acceptingUntil());
        assertEquals(END, new Contest("c1", "n", START, END, 0, false, null).acceptingUntil());
        assertEquals(END.plusSeconds(3600),
                new Contest("c1", "n", START, END, 3600, false, null).acceptingUntil());
    }

    // -------------------------------------------------------------------- phaseAt

    @Test
    @DisplayName("SCHEDULED strictly before startsAt")
    void scheduledBeforeStart() {
        var contest = open();
        assertEquals(ContestPhase.SCHEDULED, contest.phaseAt(START.minusSeconds(3600)));
        assertEquals(ContestPhase.SCHEDULED, contest.phaseAt(START.minusNanos(1)));
    }

    @Test
    @DisplayName("RUNNING at exactly startsAt and at exactly endsAt — both boundaries inclusive")
    void runningOnInclusiveBoundaries() {
        var contest = open();
        assertEquals(ContestPhase.RUNNING, contest.phaseAt(START));
        assertEquals(ContestPhase.RUNNING, contest.phaseAt(START.plusNanos(1)));
        assertEquals(ContestPhase.RUNNING, contest.phaseAt(END.minusNanos(1)));
        assertEquals(ContestPhase.RUNNING, contest.phaseAt(END));
    }

    @Test
    @DisplayName("GRACE from one nanosecond after endsAt up to and including acceptingUntil")
    void graceCoversItsWholeWindowInclusive() {
        var contest = open();
        assertEquals(ContestPhase.GRACE, contest.phaseAt(END.plusNanos(1)));
        assertEquals(ContestPhase.GRACE, contest.phaseAt(END.plusSeconds(GRACE).minusNanos(1)));
        assertEquals(ContestPhase.GRACE, contest.phaseAt(contest.acceptingUntil()));
    }

    @Test
    @DisplayName("FINALISING one nanosecond after the grace window ends")
    void finalisingJustAfterGrace() {
        var contest = open();
        assertEquals(ContestPhase.FINALISING, contest.phaseAt(contest.acceptingUntil().plusNanos(1)));
        assertEquals(ContestPhase.FINALISING, contest.phaseAt(END.plusSeconds(86_400)));
    }

    @Test
    @DisplayName("a zero grace window leaves no GRACE phase at all")
    void zeroGraceSkipsGraceEntirely() {
        var contest = new Contest("c1", "n", START, END, 0, false, null);
        assertEquals(ContestPhase.RUNNING, contest.phaseAt(END));
        assertEquals(ContestPhase.FINALISING, contest.phaseAt(END.plusNanos(1)));
    }

    @Test
    @DisplayName("FINAL whenever finalised, whatever the clock says")
    void finalisedOverridesTheClock() {
        var contest = finalised();
        for (var now : new Instant[] {
                START.minusSeconds(3600), START, END, END.plusSeconds(GRACE),
                END.plusSeconds(GRACE + 1), END.plusSeconds(86_400)}) {
            assertEquals(ContestPhase.FINAL, contest.phaseAt(now),
                    () -> "expected FINAL at " + now);
        }
    }

    // ------------------------------------------------------------ readyToFinalise

    @Test
    @DisplayName("not ready to finalise while the contest is still accepting")
    void notReadyWhileAccepting() {
        var contest = open();
        assertFalse(contest.readyToFinalise(START));
        assertFalse(contest.readyToFinalise(END));
        assertFalse(contest.readyToFinalise(END.plusNanos(1)));
        // The last accepted instant is still inside the window, not past it.
        assertFalse(contest.readyToFinalise(contest.acceptingUntil()));
    }

    @Test
    @DisplayName("ready to finalise from one nanosecond past the grace window")
    void readyOnceGraceHasElapsed() {
        var contest = open();
        assertTrue(contest.readyToFinalise(contest.acceptingUntil().plusNanos(1)));
        assertTrue(contest.readyToFinalise(END.plusSeconds(86_400)));
    }

    @Test
    @DisplayName("an already finalised contest is never ready again — finaliseIfDue must be a no-op")
    void finalisedIsNeverReadyAgain() {
        var contest = finalised();
        assertFalse(contest.readyToFinalise(contest.acceptingUntil().plusNanos(1)));
        assertFalse(contest.readyToFinalise(END.plusSeconds(86_400)));
    }

    // ---------------------------------------------------------------- constructor

    // These guards are programmer errors, not caller-facing rejections, so they are
    // IllegalArgumentException — a LeaderboardException with a RejectionReason is
    // what the submission path throws, not what a malformed record throws.
    @Test
    @DisplayName("constructor rejects endsAt equal to or before startsAt")
    void rejectsNonPositiveWindow() {
        var equal = assertThrows(IllegalArgumentException.class,
                () -> new Contest("c1", "n", START, START, GRACE, false, null));
        assertTrue(equal.getMessage().contains("endsAt"));

        assertThrows(IllegalArgumentException.class,
                () -> new Contest("c1", "n", END, START, GRACE, false, null));
        assertThrows(IllegalArgumentException.class,
                () -> new Contest("c1", "n", START, START.minusNanos(1), GRACE, false, null));
    }

    @Test
    @DisplayName("constructor rejects a negative grace window but allows zero")
    void rejectsNegativeGrace() {
        var thrown = assertThrows(IllegalArgumentException.class,
                () -> new Contest("c1", "n", START, END, -1, false, null));
        assertTrue(thrown.getMessage().contains("graceWindowSeconds"));

        assertEquals(0, new Contest("c1", "n", START, END, 0, false, null).graceWindowSeconds());
    }

    @Test
    @DisplayName("constructor rejects null identity and window fields")
    void rejectsNulls() {
        assertThrows(NullPointerException.class,
                () -> new Contest(null, "n", START, END, GRACE, false, null));
        assertThrows(NullPointerException.class,
                () -> new Contest("c1", null, START, END, GRACE, false, null));
        assertThrows(NullPointerException.class,
                () -> new Contest("c1", "n", null, END, GRACE, false, null));
        assertThrows(NullPointerException.class,
                () -> new Contest("c1", "n", START, null, GRACE, false, null));
    }
}
