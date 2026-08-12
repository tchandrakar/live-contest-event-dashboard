package com.contest.leaderboard.service;

import com.contest.leaderboard.exception.LeaderboardException;
import com.contest.leaderboard.exception.RejectionReason;
import com.contest.leaderboard.model.Contest;
import com.contest.leaderboard.model.ContestPhase;
import com.contest.leaderboard.model.Entry;
import com.contest.leaderboard.util.MonotonicClock;

import java.time.Instant;

/**
 * Validates and stamps an incoming submission before anything durable happens.
 *
 * <p>Two timestamps do two different jobs here, and confusing them is the most
 * likely way to get this wrong:
 *
 * <table border="1">
 *   <caption>The two timestamps</caption>
 *   <tr><th></th><th>set by</th><th>used for</th><th>never used for</th></tr>
 *   <tr><td>{@code attemptTime}</td><td>the client</td>
 *       <td>eligibility — was the attempt made inside the window?</td>
 *       <td>ranking; it is spoofable</td></tr>
 *   <tr><td>{@code submittedAt}</td><td>this class, on receipt</td>
 *       <td>the arrival cutoff, and display</td>
 *       <td>ranking; {@code seq} does that</td></tr>
 * </table>
 *
 * <p><b>A fast client clock is clamped, not rejected.</b> Phone clocks running a
 * few seconds fast are ordinary, not fraud, and rejecting on skew would discard
 * every submission that player makes for the whole contest with no recovery path
 * (ARCHITECTURE-REVIEW.md F7). Clamping to {@code min(attemptTime, submittedAt)}
 * gives the same protection — a fast clock cannot buy eligibility, because the
 * clamped value can never exceed server receipt time — with no false rejections.
 * Backdating buys nothing either, since {@code attemptTime} never touches the
 * ordering.
 */
public final class SubmissionGate {

    private static final int MAX_ID_LENGTH = 128;

    private final MonotonicClock clock;

    public SubmissionGate(MonotonicClock clock) {
        this.clock = clock;
    }

    /**
     * A submission that has passed validation and been stamped, ready to be
     * written. The database re-checks the contest phase inside the write
     * transaction; this decision is the fast path, not the enforcement point.
     */
    public record Stamped(
            String contestId,
            String userId,
            int score,
            long seq,
            Instant submittedAt,
            Instant effectiveAttemptTime) {
    }

    /**
     * @param attemptTime when the player says the attempt happened; null means
     *                    "now", i.e. trust the server's receipt time
     * @throws LeaderboardException if the submission is invalid or too late
     */
    public Stamped admit(Contest contest, String userId, int score, Instant attemptTime,
                         long seq) {
        // Stamp first. Everything below is arithmetic on an already-fixed instant,
        // so validation cost can never eat into the player's grace window.
        Instant submittedAt = clock.now();

        validateId(userId, "userId");
        if (score < Entry.MIN_SCORE || score > Entry.MAX_SCORE) {
            throw LeaderboardException.invalid(
                    "score must be between " + Entry.MIN_SCORE + " and " + Entry.MAX_SCORE
                            + ", got " + score);
        }

        Instant effectiveAttemptTime = clampAttemptTime(attemptTime, submittedAt);

        ContestPhase phase = contest.phaseAt(submittedAt);
        switch (phase) {
            case SCHEDULED -> throw new LeaderboardException(RejectionReason.CONTEST_NOT_STARTED,
                    "contest '" + contest.contestId() + "' starts at " + contest.startsAt());
            case FINALISING, FINAL -> throw LeaderboardException.closed(
                    "contest '" + contest.contestId() + "' stopped accepting submissions at "
                            + contest.acceptingUntil());
            case RUNNING, GRACE -> {
                // In GRACE the contest is over; only attempts made before the end
                // still count. This is what stops a slow network from costing an
                // honest player an in-time attempt, without extending the contest.
                if (effectiveAttemptTime.isAfter(contest.endsAt())) {
                    throw LeaderboardException.closed(
                            "contest '" + contest.contestId() + "' ended at " + contest.endsAt()
                                    + "; the attempt was made after it");
                }
            }
        }

        return new Stamped(contest.contestId(), userId, score, seq, submittedAt,
                effectiveAttemptTime);
    }

    private static Instant clampAttemptTime(Instant attemptTime, Instant submittedAt) {
        if (attemptTime == null || attemptTime.isAfter(submittedAt)) {
            return submittedAt;
        }
        return attemptTime;
    }

    private static void validateId(String value, String field) {
        if (value == null || value.isBlank()) {
            throw LeaderboardException.invalid(field + " must not be blank");
        }
        if (value.length() > MAX_ID_LENGTH) {
            throw LeaderboardException.invalid(
                    field + " must be at most " + MAX_ID_LENGTH + " characters");
        }
    }
}
