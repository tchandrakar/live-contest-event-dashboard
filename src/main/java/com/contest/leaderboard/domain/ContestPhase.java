package com.contest.leaderboard.domain;

/**
 * Where a contest sits in its lifecycle.
 *
 * <p>Only {@link #FINAL} is stored in the database. The rest are derived from
 * the clock by {@link Contest#phaseAt}, so there is no scheduler write that can
 * lag reality and no intermediate state a crash can strand.
 */
public enum ContestPhase {

    /** Created, but its start time has not arrived. Submissions are refused. */
    SCHEDULED,

    /** Open for business. */
    RUNNING,

    /**
     * Past {@code endsAt}, inside the grace window. Accepts a submission only
     * if the attempt itself was made at or before {@code endsAt} — so a player
     * who pressed submit in time is not punished for a slow network hop.
     */
    GRACE,

    /**
     * Past the grace window, but the final standings have not been written yet.
     * Submissions are refused. Reads still serve live ranks.
     */
    FINALISING,

    /** Standings are written and immutable. */
    FINAL
}
