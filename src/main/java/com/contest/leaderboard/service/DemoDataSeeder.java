package com.contest.leaderboard.service;

import com.contest.leaderboard.config.Config;
import com.contest.leaderboard.model.Contest;
import com.contest.leaderboard.model.Entry;
import com.contest.leaderboard.repository.ContestRepository;
import com.contest.leaderboard.repository.EntryRepository;
import com.contest.leaderboard.util.MonotonicClock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Fills an empty database with one large contest, so the board has something to show
 * the first time someone opens it.
 *
 * <p>An empty leaderboard tells you nothing: the interesting behaviour of this system
 * — a rank deep in the pack, a top-N that must not rescan everyone, a tie-break that
 * decides most of the board — only appears at scale. Seeding 100,000 participants at
 * startup means the first request already exercises the real path.
 *
 * <h2>Idempotent by construction</h2>
 * <p>Seeding is skipped when the contest already has entries, so restarting is cheap
 * and repeated starts never double-write. The check and the load run inside one
 * transaction taking {@code FOR UPDATE} on the contest row, so two processes racing to
 * seed the same database cannot both decide it is empty — the loser finds the winner's
 * rows and does nothing.
 *
 * <h2>Generated, not checked in</h2>
 * <p>The data comes from a fixed {@link Random} seed rather than a committed SQL file.
 * It is byte-identical on every machine and every run, which is what a checked-in
 * fixture buys you, without putting several megabytes of INSERT statements in the
 * repository or forcing the load to happen unconditionally as a migration.
 */
public final class DemoDataSeeder {

    private static final Logger log = LoggerFactory.getLogger(DemoDataSeeder.class);

    /** Fixed so every machine gets the same board. Changing it changes the data. */
    private static final long RANDOM_SEED = 20_260_812L;

    /** Bulk loading legitimately outlives the request path's sub-second budget. */
    private static final int SEED_STATEMENT_TIMEOUT_MILLIS = 120_000;

    /** Rows per COPY round trip. Large enough to amortise, small enough to bound heap. */
    private static final int BATCH_SIZE = 10_000;

    /**
     * Distinct achievable scores. Real contests are coarse — a quiz has a fixed number
     * of questions — so 100k players spread over ~2,000 values puts roughly 50 players
     * on each score. That matters: it makes the tie-break decide most of the board
     * rather than a rare edge (ARCHITECTURE-REVIEW F12), and it exercises RankIndex's
     * per-score bucket rather than leaving every player alone on their own score.
     */
    private static final int DISTINCT_SCORES = 2_000;
    private static final int SCORE_STEP = Entry.MAX_SCORE / DISTINCT_SCORES;

    private final ContestRepository contests;
    private final EntryRepository entries;
    private final ContestRuntimeRegistry runtimes;
    private final MonotonicClock clock;
    private final Config config;

    public DemoDataSeeder(ContestRepository contests, EntryRepository entries,
                          ContestRuntimeRegistry runtimes, MonotonicClock clock, Config config) {
        this.contests = contests;
        this.entries = entries;
        this.runtimes = runtimes;
        this.clock = clock;
        this.config = config;
    }

    /** What a seeding attempt did, for logging and for tests to assert on. */
    public record Result(boolean seeded, String contestId, int participants, long millis) {

        public static Result skipped(String contestId, int existing) {
            return new Result(false, contestId, existing, 0L);
        }
    }

    /**
     * Seeds the demo contest if it has no entries yet.
     *
     * @return what happened; {@code seeded=false} means it was already there
     */
    public Result seedIfAbsent() {
        if (!config.seedOnStart() || config.seedParticipants() <= 0) {
            return Result.skipped(config.seedContestId(), 0);
        }

        String contestId = config.seedContestId();
        int participants = config.seedParticipants();
        long startedAt = System.nanoTime();

        Result result = contests.database().inTransaction(connection -> {
            // Every request-path transaction runs under a sub-second statement timeout,
            // because a request that slow has already missed its budget. Bulk-loading
            // 100k rows is the one thing here that legitimately takes longer than that,
            // so raise the ceiling for this transaction only. SET LOCAL reverts on
            // commit, so the request path is unaffected.
            try (var s = connection.createStatement()) {
                s.execute("SET LOCAL statement_timeout = " + SEED_STATEMENT_TIMEOUT_MILLIS);
            }

            Contest contest = contests.lockExclusive(connection, contestId).orElse(null);
            if (contest == null) {
                // The window is deliberately wide and already open: the contest should be
                // RUNNING the moment the process finishes starting, so a visitor can
                // submit into it without first having to create anything.
                Instant now = clock.now();
                contest = contests.create(connection, new Contest(
                        contestId,
                        // Grouped, because this name is rendered verbatim in the UI and
                        // "100000 participants" reads as noise next to every other
                        // figure on the page.
                        String.format("Demo contest — %,d participants", participants),
                        now.minusSeconds(3_600),
                        now.plusSeconds(86_400),
                        5,
                        false,
                        null));
            }

            int existing = entries.countEntries(connection, contestId);
            if (existing > 0) {
                return Result.skipped(contestId, existing);
            }

            long written = 0;
            var random = new Random(RANDOM_SEED);
            Instant windowOpenedAt = contest.startsAt();
            var batch = new ArrayList<Entry>(BATCH_SIZE);

            for (int i = 1; i <= participants; i++) {
                batch.add(generate(contestId, i, random, windowOpenedAt));
                if (batch.size() == BATCH_SIZE || i == participants) {
                    written += entries.copyIn(connection, batch);
                    batch.clear();
                }
            }
            return new Result(true, contestId, (int) written,
                    (System.nanoTime() - startedAt) / 1_000_000);
        });

        if (result.seeded()) {
            // The in-heap rank index is derived from the table, and these rows arrived
            // behind its back. Dropping the runtime forces a rebuild on first use.
            runtimes.evict(contestId);
            log.info("seeded contest '{}' with {} participants in {} ms",
                    result.contestId(), result.participants(), result.millis());
        } else if (result.participants() > 0) {
            log.info("contest '{}' already holds {} entries — not seeding",
                    result.contestId(), result.participants());
        }
        return result;
    }

    /**
     * One participant. {@code seq} is the loop index, which makes arrival order equal
     * player order and keeps the tie-break deterministic; a real contest allocates the
     * same way, one increment per admitted submission.
     */
    private Entry generate(String contestId, int index, Random random, Instant windowOpenedAt) {
        int score = random.nextInt(DISTINCT_SCORES) * SCORE_STEP;
        // Spread arrivals across the hour the window has been open, so submitted_at
        // looks like traffic rather than a single instant.
        Instant submittedAt = windowOpenedAt.plusMillis(random.nextInt(3_600_000));
        return new Entry(contestId, "player" + index, score, index, submittedAt, submittedAt);
    }
}
