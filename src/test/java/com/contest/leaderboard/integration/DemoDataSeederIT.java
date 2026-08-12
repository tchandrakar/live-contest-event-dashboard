package com.contest.leaderboard.integration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.contest.leaderboard.config.Config;
import com.contest.leaderboard.model.ContestPhase;
import com.contest.leaderboard.model.RankedEntry;
import com.contest.leaderboard.service.DemoDataSeeder;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * Startup seeding: the board has to be populated the first time someone looks at it,
 * and starting again must not double-load it.
 *
 * <p>Seeded at a fraction of the production 100,000 so the suite stays quick. The
 * properties under test — idempotency, determinism, and that the rank index rebuilds
 * from the bulk-loaded rows — do not depend on the row count.
 */
class DemoDataSeederIT extends PostgresIntegrationTest {

    private static final int PARTICIPANTS = 5_000;

    private DemoDataSeeder seederFor(String contestId, int participants, boolean enabled) {
        Config seedConfig = new Config(
                config.jdbcUrl(), config.dbUser(), config.dbPassword(), config.poolSize(),
                config.httpPort(), config.topNCacheTtlSeconds(), config.maxLeaderboardLimit(),
                config.lifecycleTickSeconds(), enabled, contestId, participants);
        return new DemoDataSeeder(contests, entries, runtimes, clock, seedConfig);
    }

    @Test
    @DisplayName("an empty database is seeded, and the contest is open for business")
    void seedsAnEmptyDatabase() {
        var result = seederFor("seed-fresh", PARTICIPANTS, true).seedIfAbsent();

        assertTrue(result.seeded(), "an empty database must be seeded");
        assertEquals(PARTICIPANTS, result.participants());
        assertEquals(PARTICIPANTS, entries.countEntries("seed-fresh"));

        // The point of seeding is that the thing is immediately usable.
        var contest = service.getContest("seed-fresh");
        assertEquals(ContestPhase.RUNNING, contest.phaseAt(clock.now()),
                "the seeded contest must already be accepting submissions");
    }

    @Test
    @DisplayName("seeding twice does not double-load — the second run is a no-op")
    void seedingIsIdempotent() {
        var seeder = seederFor("seed-twice", PARTICIPANTS, true);

        var first = seeder.seedIfAbsent();
        var second = seeder.seedIfAbsent();

        assertTrue(first.seeded());
        assertFalse(second.seeded(), "the second run must not seed again");
        assertEquals(PARTICIPANTS, second.participants(),
                "the skip result reports how many rows were already there");
        assertEquals(PARTICIPANTS, entries.countEntries("seed-twice"),
                "row count must be unchanged by the second run");
    }

    @Test
    @DisplayName("the flag is honoured: seeding off leaves the database empty")
    void seedingCanBeDisabled() {
        var result = seederFor("seed-disabled", PARTICIPANTS, false).seedIfAbsent();

        assertFalse(result.seeded());
        assertEquals(0, entries.countEntries("seed-disabled"));
        assertTrue(contests.find("seed-disabled").isEmpty(),
                "a disabled seeder must not even create the contest");
    }

    @Test
    @DisplayName("the seeded board reads back correctly through the rank index")
    void seededDataIsQueryable() {
        seederFor("seed-query", PARTICIPANTS, true).seedIfAbsent();

        // The rows were bulk-loaded with COPY, behind the in-heap index's back. This is
        // the test that the index rebuilds itself from them on first touch rather than
        // reporting an empty board.
        assertEquals(PARTICIPANTS, service.submitterCount("seed-query"));

        List<RankedEntry> top = service.getLeaderboard("seed-query", 50);
        assertEquals(50, top.size());
        assertEquals(1, top.get(0).rank());
        for (int i = 1; i < top.size(); i++) {
            assertTrue(top.get(i - 1).score() >= top.get(i).score(), "board must descend by score");
            assertEquals(i + 1, top.get(i).rank(), "ranks must be dense");
        }

        // A player deep in the pack is the case an empty database cannot exercise at all.
        var midfield = service.getMyRank("seed-query", "player" + (PARTICIPANTS / 2));
        assertTrue(midfield.rank() >= 1 && midfield.rank() <= PARTICIPANTS);
        assertEquals(PARTICIPANTS, service.submitterCount("seed-query"));
    }

    @Test
    @DisplayName("the generated data is deterministic across runs")
    void generatedDataIsDeterministic() {
        seederFor("seed-a", 1_000, true).seedIfAbsent();
        seederFor("seed-b", 1_000, true).seedIfAbsent();

        List<RankedEntry> a = service.getLeaderboard("seed-a", 25);
        List<RankedEntry> b = service.getLeaderboard("seed-b", 25);

        assertEquals(a, b, "a fixed random seed must produce the same board every time");
    }

    @Test
    @DisplayName("scores cluster, so the tie-break decides most of the board")
    void scoresClusterSoTheTieBreakMatters() {
        seederFor("seed-clustered", PARTICIPANTS, true).seedIfAbsent();

        List<RankedEntry> board = service.getLeaderboard("seed-clustered", 100);
        long distinctScores = board.stream().map(RankedEntry::score).distinct().count();

        // If every player sat on their own score the tie-break would never fire and the
        // seeded data would not exercise the interesting path (ARCHITECTURE-REVIEW F12).
        assertNotEquals(board.size(), distinctScores,
                "seeded scores must collide, otherwise the tie-break is never exercised");

        // Colliding scores must still produce strictly distinct, dense ranks.
        long distinctRanks = board.stream().map(RankedEntry::rank).distinct().count();
        assertEquals(board.size(), distinctRanks, "ranks must stay unique despite tied scores");
    }
}
