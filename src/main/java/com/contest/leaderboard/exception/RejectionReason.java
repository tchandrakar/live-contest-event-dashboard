package com.contest.leaderboard.exception;

/**
 * Why a request could not be served. These are domain outcomes; the mapping to
 * HTTP status codes lives in the api layer so nothing here depends on transport.
 */
public enum RejectionReason {

    /** Malformed or out-of-range input. Terminal — retrying will not help. */
    INVALID_SUBMISSION,

    /** No contest with that id. */
    CONTEST_NOT_FOUND,

    /** The contest exists but has not started. Retrying after startsAt will work. */
    CONTEST_NOT_STARTED,

    /**
     * The attempt was made after the contest ended, or the request arrived past
     * the grace window, or the standings are already final. Terminal.
     */
    CONTEST_CLOSED,

    /** No entry for that player — they have not submitted. */
    ENTRY_NOT_FOUND,

    /** The store could not be reached. Retrying is safe: the merge is idempotent. */
    STORE_UNAVAILABLE
}
