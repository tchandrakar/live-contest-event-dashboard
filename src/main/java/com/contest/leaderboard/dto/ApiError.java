package com.contest.leaderboard.dto;

import com.contest.leaderboard.exception.RejectionReason;

/**
 * The single error envelope every failure response uses. The code is the RejectionReason name so
 * clients branch on a stable enum rather than on the HTTP status, which is lossy - CONTEST_NOT_STARTED
 * and CONTEST_CLOSED both answer 409 and mean very different things to a submitter.
 */
public record ApiError(String code, String message) {

    public static ApiError of(RejectionReason reason, String message) {
        return new ApiError(reason.name(), message);
    }
}
