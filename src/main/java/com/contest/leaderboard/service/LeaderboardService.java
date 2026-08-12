package com.contest.leaderboard.service;

import com.contest.leaderboard.config.Config;
import com.contest.leaderboard.exception.LeaderboardException;
import com.contest.leaderboard.exception.RejectionReason;
import com.contest.leaderboard.model.Contest;
import com.contest.leaderboard.model.ContestRuntime;
import com.contest.leaderboard.model.Entry;
import com.contest.leaderboard.model.LeaderboardPage;
import com.contest.leaderboard.model.RankIndex;
import com.contest.leaderboard.model.RankedEntry;
import com.contest.leaderboard.repository.ContestRepository;
import com.contest.leaderboard.repository.Database;
import com.contest.leaderboard.repository.EntryRepository;
import com.contest.leaderboard.service.ContestRuntimeRegistry;
import com.contest.leaderboard.service.SubmissionGate;
import com.contest.leaderboard.service.TopNCache;
import com.contest.leaderboard.util.MonotonicClock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.OptionalInt;

/**
 * The application service: it owns the transaction boundaries, and therefore it
 * owns the correctness of this system.
 *
 * <p>Three rules hold everything else up:
 *
 * <ol>
 *   <li><b>One submission is one transaction.</b> No coalescer, no batching. Postgres
 *       already amortises fsyncs across concurrent committers via group commit, so a
 *       userspace batcher would only reimplement it with worse failure semantics
 *       (ARCHITECTURE-REVIEW.md F5).
 *   <li><b>The freeze is a database lock, not a cached flag.</b> Submitters take
 *       {@code FOR SHARE} on the contest row and finalisation takes {@code FOR UPDATE},
 *       so no write can slip past the barrier no matter what any in-process cache
 *       believes (F3).
 *   <li><b>Nothing is published before it is durable.</b> The in-heap rank index and
 *       the top-N cache are only touched after the transaction commits.
 * </ol>
 */
public final class LeaderboardService {

    private static final Logger LOG = LoggerFactory.getLogger(LeaderboardService.class);

    /** Mirrors SubmissionGate's limit on userId, and the schema's text keys. */
    private static final int MAX_ID_LENGTH = 128;

    /** A neighbourhood is context, not a page: past ~50 either side it is just a slower board. */
    private static final int MAX_NEIGHBOUR_WINDOW = 50;

    private final Database db;
    private final ContestRepository contests;
    private final EntryRepository entries;
    private final ContestRuntimeRegistry runtimes;
    private final SubmissionGate gate;
    private final TopNCache topNCache;
    private final MonotonicClock clock;
    private final Config config;

    public LeaderboardService(ContestRepository contests, EntryRepository entries,
                              ContestRuntimeRegistry runtimes, SubmissionGate gate,
                              TopNCache topNCache, MonotonicClock clock, Config config) {
        // The write path spans two repositories inside a single transaction, so this
        // service — not either repository — has to own the connection.
        this(contests.database(), contests, entries, runtimes, gate, topNCache, clock, config);
    }

    public LeaderboardService(Database db, ContestRepository contests, EntryRepository entries,
                              ContestRuntimeRegistry runtimes, SubmissionGate gate,
                              TopNCache topNCache, MonotonicClock clock, Config config) {
        this.db = db;
        this.contests = contests;
        this.entries = entries;
        this.runtimes = runtimes;
        this.gate = gate;
        this.topNCache = topNCache;
        this.clock = clock;
        this.config = config;
    }

    // --- contests -----------------------------------------------------------

    public Contest createContest(String contestId, String name, Instant startsAt, Instant endsAt,
                                 int graceWindowSeconds) {
        // Validate here rather than letting Contest's compact constructor throw:
        // IllegalArgumentException would surface as a 500, and every one of these is
        // a caller error that owes the caller a 400.
        if (contestId == null || contestId.isBlank()) {
            throw LeaderboardException.invalid("contestId must not be blank");
        }
        if (contestId.length() > MAX_ID_LENGTH) {
            throw LeaderboardException.invalid(
                    "contestId must be at most " + MAX_ID_LENGTH + " characters");
        }
        if (name == null || name.isBlank()) {
            throw LeaderboardException.invalid("name must not be blank");
        }
        if (endsAt == null) {
            throw LeaderboardException.invalid("endsAt is required");
        }
        // A null start means "starts now", read from the monotonic clock so the
        // contest window and the submission cutoff share one time source (F11).
        Instant effectiveStart = startsAt == null ? clock.now() : startsAt;
        if (!endsAt.isAfter(effectiveStart)) {
            throw LeaderboardException.invalid(
                    "endsAt (" + endsAt + ") must be after startsAt (" + effectiveStart + ")");
        }
        if (graceWindowSeconds < 0) {
            throw LeaderboardException.invalid("graceWindowSeconds must not be negative");
        }

        Contest created = contests.create(
                new Contest(contestId, name, effectiveStart, endsAt, graceWindowSeconds, false, null));
        LOG.info("created contest '{}' running {} to {} (+{}s grace)",
                contestId, effectiveStart, endsAt, graceWindowSeconds);
        return created;
    }

    public Contest getContest(String contestId) {
        return contests.find(contestId)
                .orElseThrow(() -> LeaderboardException.contestNotFound(contestId));
    }

    public List<Contest> listContests() {
        return contests.findAll();
    }

    // --- write path ---------------------------------------------------------

    /**
     * Records a submission, keeping it only if it beats the player's current entry.
     *
     * <p>A submission that is <em>not</em> an improvement is a success, not an error.
     * That is the whole duplicate- and out-of-order-delivery story: the conditional
     * upsert absorbs a replayed or late-arriving request by declining to apply it, so
     * no dedupe table, no idempotency key and no submission history is needed.
     */
    public void submitScore(String contestId, String userId, int score, Instant attemptTime) {
        Applied applied = db.inTransaction(c -> {
            // FOR SHARE. Share locks do not conflict with each other, so submitters
            // never serialise against one another — but finalisation's FOR UPDATE
            // waits for every one of them to commit and blocks new ones from
            // starting. That is what makes the freeze real rather than advisory (F3).
            Contest contest = contests.lockShared(c, contestId)
                    .orElseThrow(() -> LeaderboardException.contestNotFound(contestId));

            if (contest.finalised()) {
                throw LeaderboardException.closed(
                        "contest '" + contestId + "' is final and no longer accepts submissions");
            }

            // Resolved only after the contest is known to exist: forContest allocates
            // a rank index sized to the score domain, so doing it before this check
            // would let an unauthenticated caller allocate megabytes per bogus id.
            ContestRuntime runtime = runtimes.forContest(contestId);

            // seq is the tie-break key, taken from a per-contest counter rather than
            // a wall-clock stamp: it cannot collide under load and cannot be
            // reordered by an NTP step (F11, F12).
            long seq = runtime.nextSeq();

            // The gate re-checks the phase against the clock. Redundant with the
            // finalised() check above and deliberately so — that one catches the
            // durable FINAL state, this one catches a contest that has run past its
            // grace window but has not been finalised yet.
            SubmissionGate.Stamped stamped = gate.admit(contest, userId, score, attemptTime, seq);

            return new Applied(runtime, entries.upsertIfBetter(c, stamped).orElse(null));
        });

        // Post-commit, and only post-commit. The player is told the submission
        // succeeded only after the row is durable, so publishing the new rank here
        // can never contradict what the database holds. Moving this above the commit
        // would publish a rank for a write that might still roll back — a rank for a
        // score that never existed.
        if (applied.placement() != null) {
            RankIndex.Placement p = applied.placement();
            applied.runtime().rankIndex().put(userId, p.score(), p.seq());
            topNCache.invalidate(contestId);
        }
    }

    // --- read paths ---------------------------------------------------------

    public List<RankedEntry> getLeaderboard(String contestId, int limit) {
        if (limit < 1) {
            throw LeaderboardException.invalid("limit must be at least 1, got " + limit);
        }
        // Clamp rather than reject above the maximum: an unbounded caller-supplied
        // limit is a free full-contest scan for anyone who asks (F14).
        int effectiveLimit = Math.min(limit, config.maxLeaderboardLimit());

        Contest contest = getContest(contestId);
        if (contest.finalised()) {
            // No cache: the standings are stored and can no longer change, so a TTL
            // would only add a way to be wrong.
            return entries.findTopFinal(contestId, effectiveLimit);
        }
        // One cached top-N per contest, always loaded at full depth so a limit=10 and
        // a limit=100 request share the same entry instead of fragmenting the cache.
        return topNCache.get(contestId, effectiveLimit,
                () -> entries.findTopLive(contestId, config.maxLeaderboardLimit()));
    }

    /**
     * Any window onto the board, so the 99,900 players below the top-N stop being invisible.
     *
     * <p>Deliberately not routed through {@link TopNCache}. That cache holds exactly one
     * top-N list per contest and is invalidated on every improving submission; keying it by
     * offset as well would either grow it without bound — a contest of 100,000 players has
     * 10,000 pages of ten — or, if bounded, reduce its hit rate to noise for the one query
     * that actually repeats. {@link #getLeaderboard} stays the cached fast path for the
     * common "show me the top" case; deep pages are rare, indexed and cheap enough to serve
     * from the store each time.
     */
    public LeaderboardPage getLeaderboardPage(String contestId, int offset, int limit) {
        if (offset < 0) {
            throw LeaderboardException.invalid("offset must not be negative, got " + offset);
        }
        if (limit < 1) {
            throw LeaderboardException.invalid("limit must be at least 1, got " + limit);
        }
        int effectiveLimit = Math.min(limit, config.maxLeaderboardLimit());

        Contest contest = getContest(contestId);
        // The denominator the client needs to render "2,340-2,349 of 100,000", and the only
        // thing that makes hasMore answerable without a second round trip.
        int total = submitterCount(contestId);

        List<RankedEntry> page = contest.finalised()
                ? entries.findPageFinal(contestId, offset, effectiveLimit)
                : entries.findPageLive(contestId, offset, effectiveLimit);
        return LeaderboardPage.of(page, offset, effectiveLimit, total);
    }

    /**
     * This player's live rank.
     *
     * <p><b>Rank is over submitters, not over everyone registered.</b> A player who has
     * never submitted has no rank at all and gets {@code ENTRY_NOT_FOUND} — that is the
     * brief's {@code not found} case, which the original design had no branch for
     * (ARCHITECTURE-REVIEW.md F6). A player on score 0 outranks a non-submitter.
     */
    public RankedEntry getMyRank(String contestId, String userId) {
        Contest contest = getContest(contestId);
        if (contest.finalised()) {
            return entries.findFinal(contestId, userId)
                    .orElseThrow(() -> notSubmitted(contestId, userId));
        }

        // Exact and live, from the in-heap Fenwick index: no COUNT(*), no rank cache,
        // and therefore no staleness window in which two players are both rank 7
        // (F2, F4).
        RankIndex index = runtimes.forContest(contestId).rankIndex();
        RankIndex.Placement placement = index.placementOf(userId)
                .orElseThrow(() -> notSubmitted(contestId, userId));
        // Score first, then rank. These are two lock acquisitions, so a concurrent
        // improvement can land between them; in this order the player sees a rank at
        // least as fresh as the score, never the reverse ("score up, rank unchanged"),
        // which is the reading that looks rigged (F4).
        int rank = index.rankOf(userId).orElseThrow(() -> notSubmitted(contestId, userId));
        return new RankedEntry(userId, placement.score(), rank);
    }

    /**
     * The players immediately above and below one player.
     *
     * <p>This is the view a competitor actually wants. At 100,000 players a rank number on
     * its own says nothing: "47,231" does not tell you whether the player ahead is one point
     * up or ten thousand, whether you moved because you improved or because someone above you
     * did, or how much a single attempt is worth. The neighbours answer all three.
     *
     * <p>Rank is resolved first — by exactly the route {@link #getMyRank} uses, stored
     * standings once final and the in-heap index while live — and the surrounding rows are
     * then fetched through {@link #getLeaderboardPage}, so ordering, clamping and the
     * live/final split cannot drift between this view and the board it is a window into.
     */
    public LeaderboardPage getNeighbourhood(String contestId, String userId, int window) {
        int effectiveWindow = Math.clamp(window, 1, MAX_NEIGHBOUR_WINDOW);

        Contest contest = getContest(contestId);
        int rank = contest.finalised()
                ? entries.findFinal(contestId, userId)
                        .orElseThrow(() -> notSubmitted(contestId, userId)).rank()
                : runtimes.forContest(contestId).rankIndex().rankOf(userId)
                        .orElseThrow(() -> notSubmitted(contestId, userId));

        // Ranks are 1-based, offsets are 0-based. Near the top the window is truncated rather
        // than shifted down: rank 2 shows one player above it, not five taken from below.
        int offset = Math.max(0, rank - effectiveWindow - 1);
        return getLeaderboardPage(contestId, offset, 2 * effectiveWindow + 1);
    }

    /**
     * Players whose id starts with the given prefix — the only way to find someone among
     * 100,000 without knowing their exact id.
     */
    public List<RankedEntry> searchPlayers(String contestId, String query, int limit) {
        if (query == null || query.isBlank()) {
            throw LeaderboardException.invalid("query must not be blank");
        }
        String prefix = query.trim();
        int effectiveLimit = Math.clamp(limit, 1, config.maxLeaderboardLimit());

        Contest contest = getContest(contestId);
        if (contest.finalised()) {
            // Rank is a stored column now, so the store can return it with the match.
            return entries.searchFinal(contestId, prefix, effectiveLimit);
        }

        // Live, rank lives only in the in-heap index, so each match has to be joined to it
        // here. A row can be committed a moment before the post-commit publish applies it to
        // the index (see submitScore), and a player the index does not know yet is dropped
        // rather than shown with a guessed or zero rank — one fewer result is a smaller lie
        // than a wrong position on the board.
        RankIndex index = runtimes.forContest(contestId).rankIndex();
        var ranked = new ArrayList<RankedEntry>();
        for (Entry match : entries.searchLive(contestId, prefix, effectiveLimit)) {
            index.rankOf(match.userId())
                    .ifPresent(rank -> ranked.add(new RankedEntry(match.userId(), match.score(), rank)));
        }
        // The store returns matches in id order; sorting by rank makes search output read
        // like the leaderboard it belongs to rather than like a database dump.
        ranked.sort(Comparator.comparingInt(RankedEntry::rank));
        return ranked;
    }

    /** The denominator behind every rank: how many players have submitted at least once. */
    public int submitterCount(String contestId) {
        Contest contest = getContest(contestId);
        return contest.finalised()
                ? entries.countFinal(contestId)
                : runtimes.forContest(contestId).rankIndex().submitterCount();
    }

    // --- finalisation -------------------------------------------------------

    /**
     * Ends the submission window now, on an operator's say-so instead of the wall clock.
     *
     * <p><b>This does not finalise the contest.</b> It moves {@code ends_at} to the current
     * instant and nothing else: the contest drops straight into GRACE, in-flight attempts
     * whose {@code attemptTime} falls inside the window still land, and the lifecycle
     * scheduler materialises the standings once the grace window closes, by exactly the path
     * a naturally-expired contest takes. Writing the final results here instead would discard
     * precisely the submissions the grace window exists to protect — a player who pressed
     * submit a second before the close would lose the attempt to network latency.
     *
     * <p>Under {@code FOR UPDATE}, so the new deadline commits with the same barrier
     * finalisation uses and no submitter can be mid-flight against the old one.
     */
    public Contest closeContest(String contestId) {
        Instant now = clock.now();

        Contest closed = db.inTransaction(c -> {
            Contest contest = contests.lockExclusive(c, contestId)
                    .orElseThrow(() -> LeaderboardException.contestNotFound(contestId));
            if (contest.finalised()) {
                throw LeaderboardException.closed(
                        "contest '" + contestId + "' is already final and cannot be closed again");
            }

            // Contest requires endsAt to be after startsAt, so a contest that has not started
            // yet closes at its own start instant. Same outcome — an empty submission window
            // that finalises one grace period later — without persisting a row that the model
            // would then refuse to read back on every subsequent request.
            Instant endsAt = now.isAfter(contest.startsAt()) ? now : contest.startsAt().plusMillis(1);
            contests.updateEndsAt(c, contestId, endsAt);
            return new Contest(contest.contestId(), contest.name(), contest.startsAt(), endsAt,
                    contest.graceWindowSeconds(), false, null);
        });

        // The cached top-N carries no phase itself, but clients re-read the board right after
        // closing; dropping it keeps the standings they see consistent with a contest that is
        // now in GRACE rather than up to a TTL behind it.
        topNCache.invalidate(contestId);
        LOG.info("closed contest '{}' at {}; finalises after {}s grace",
                contestId, closed.endsAt(), closed.graceWindowSeconds());
        return closed;
    }

    /**
     * Materialises the final standings if the contest is past its grace window.
     *
     * @return true only if this call is the one that finalised it
     */
    public boolean finaliseIfDue(String contestId) {
        Instant now = clock.now();

        OptionalInt ranked = db.inTransaction(c -> {
            // FOR UPDATE is the barrier. It waits for every in-flight submitter
            // holding FOR SHARE to commit, and blocks any new one from starting, so
            // the ROW_NUMBER() below cannot miss a row that was mid-flight (F3).
            Contest contest = contests.lockExclusive(c, contestId)
                    .orElseThrow(() -> LeaderboardException.contestNotFound(contestId));

            if (contest.finalised()) {
                // A racing finaliser — the scheduler and a startup recovery pass, say —
                // got here first; we blocked on its lock and now see its commit.
                // Finalising twice is not an error, it is just not our work.
                return OptionalInt.empty();
            }
            if (!contest.readyToFinalise(now)) {
                return OptionalInt.empty();
            }

            int rows = entries.writeFinalResults(c, contestId);
            contests.markFinal(c, contestId, now);
            return OptionalInt.of(rows);
        });

        if (ranked.isEmpty()) {
            return false;
        }

        // One transaction covers the standings and the FINAL flag together, so a crash
        // rolls back both and leaves no half-finalised contest for recovery to guess at.
        topNCache.invalidate(contestId);
        // The in-heap index is dead weight now: the standings are stored, the read path
        // no longer consults it, and it is the largest per-contest allocation we hold.
        runtimes.evict(contestId);
        LOG.info("finalised contest '{}' at {} with {} ranked entries",
                contestId, now, ranked.getAsInt());
        return true;
    }

    /**
     * Finalises every contest that is past its grace window and still OPEN.
     *
     * <p>This is what makes finalisation recoverable: a JVM that dies mid-finalisation
     * leaves the whole transaction rolled back, and the next run of this method picks
     * the contest up again. It is also why a contest with no traffic after it ends
     * still finalises — the transition is driven by a timer, not by a request, so
     * there is no dependence on someone happening to poll the board
     * (ARCHITECTURE-REVIEW.md F3).
     *
     * @return how many contests this pass actually finalised
     */
    public int recoverPendingFinalisations() {
        List<Contest> pending = contests.findAwaitingFinalisation(clock.now());
        int finalised = 0;
        for (Contest contest : pending) {
            try {
                if (finaliseIfDue(contest.contestId())) {
                    finalised++;
                    LOG.info("recovered pending finalisation for contest '{}' (ended {})",
                            contest.contestId(), contest.acceptingUntil());
                }
            } catch (LeaderboardException e) {
                // One unreachable contest must not stop the others, and must not kill
                // the scheduler thread — the next tick retries it.
                LOG.warn("could not finalise contest '{}': {} ({})",
                        contest.contestId(), e.getMessage(), e.reason());
            }
        }
        return finalised;
    }

    // --- internals ----------------------------------------------------------

    /**
     * What a committed submission leaves behind: the runtime to publish into, and the
     * placement the database settled on, or null if the submission was not an
     * improvement. Carrying the runtime out of the transaction avoids re-resolving it
     * afterwards, which would rebuild a whole index if finalisation evicted it in between.
     */
    private record Applied(ContestRuntime runtime, RankIndex.Placement placement) {
    }

    private static LeaderboardException notSubmitted(String contestId, String userId) {
        return new LeaderboardException(RejectionReason.ENTRY_NOT_FOUND,
                "player '" + userId + "' has not submitted to contest '" + contestId + "'");
    }
}
