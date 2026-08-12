package com.contest.leaderboard.exception;

/** A request that cannot be served, carrying the reason the caller should see. */
public class LeaderboardException extends RuntimeException {

    private final RejectionReason reason;

    public LeaderboardException(RejectionReason reason, String message) {
        super(message);
        this.reason = reason;
    }

    public LeaderboardException(RejectionReason reason, String message, Throwable cause) {
        super(message, cause);
        this.reason = reason;
    }

    public RejectionReason reason() {
        return reason;
    }

    public static LeaderboardException invalid(String message) {
        return new LeaderboardException(RejectionReason.INVALID_SUBMISSION, message);
    }

    public static LeaderboardException contestNotFound(String contestId) {
        return new LeaderboardException(RejectionReason.CONTEST_NOT_FOUND,
                "no contest with id '" + contestId + "'");
    }

    public static LeaderboardException closed(String message) {
        return new LeaderboardException(RejectionReason.CONTEST_CLOSED, message);
    }
}
