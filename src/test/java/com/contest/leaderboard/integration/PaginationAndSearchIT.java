package com.contest.leaderboard.integration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.contest.leaderboard.exception.LeaderboardException;
import com.contest.leaderboard.exception.RejectionReason;
import com.contest.leaderboard.model.LeaderboardPage;
import com.contest.leaderboard.model.RankedEntry;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The three views that make a 100,000-player board usable: any page of it, the players
 * either side of one competitor, and finding someone by name.
 *
 * <p>All three are integration tests because all three are claims about SQL. Paging is an
 * {@code OFFSET} against {@code contest_entry_rank_idx} while live and a bounded range scan
 * on {@code contest_result_rank_idx} once final — two different statements that have to
 * produce the same sequence, which no unit test with a fake repository could check. Search
 * is a {@code LIKE} with an {@code ESCAPE} clause, and whether the escaping works is a
 * question only the database can answer.
 *
 * <p>The fixture is built so the expected order is knowable without re-deriving it from the
 * code under test. 120 players are seeded four to a score, and inside each group of four they
 * are submitted in <em>descending</em> id order. Ties are therefore broken by {@code seq}
 * against the grain of {@code user_id}: an implementation that fell back to alphabetical order
 * would reverse every group of four and fail almost every assertion here. Because scores
 * descend as submission proceeds, the submission order <em>is</em> the board order, so
 * {@link #boardOrder} doubles as the expected ranking — index {@code i} holds rank {@code i+1}.
 *
 * <p>Two extra players are parked at the bottom whose ids begin with {@code %} and {@code _}.
 * They exist so the LIKE-metacharacter test can assert something stronger than "returns
 * nothing": a query of {@code %} must return exactly that one player, never the whole contest.
 */
class PaginationAndSearchIT extends PostgresIntegrationTest {

    private static final AtomicInteger SEQUENCE = new AtomicInteger();

    private static final int GROUPS = 30;
    /** Four players per score, so the tie-break decides most of the board rather than an edge. */
    private static final int PER_GROUP = 4;
    private static final int RANKED_PLAYERS = GROUPS * PER_GROUP;
    private static final int TOP_SCORE = 1_000;
    private static final int SCORE_STEP = 10;

    private static final String PERCENT_PLAYER = "%wildcard";
    private static final String UNDERSCORE_PLAYER = "_wildcard";

    /** 120 ranked players plus the two metacharacter-named ones at the bottom. */
    private static final int TOTAL_PLAYERS = RANKED_PLAYERS + 2;

    private String contestId;

    /** The board as it must come back: element {@code i} is the player at rank {@code i + 1}. */
    private List<String> boardOrder;

    @BeforeEach
    void seedAContestWithCollidingScores() {
        Instant now = clock.now();
        contestId = "paging-" + SEQUENCE.incrementAndGet() + "-"
                + Long.toString(System.nanoTime(), 36);
        service.createContest(contestId, "Paging and search",
                now.minusSeconds(60), now.plusSeconds(600), 5);

        var order = new ArrayList<String>(TOTAL_PLAYERS);
        for (int group = 0; group < GROUPS; group++) {
            int score = TOP_SCORE - group * SCORE_STEP;
            // Highest id first inside the group: seq and user_id then disagree, so the
            // ordering rule's second key is actually load-bearing in every assertion below.
            for (int slot = PER_GROUP - 1; slot >= 0; slot--) {
                String userId = player(group * PER_GROUP + slot);
                submitWithBackpressureRetry(contestId, userId, score);
                order.add(userId);
            }
        }
        // Scores of their own, below every group, so their ranks are fixed at the bottom
        // and the paging assertions do not have to care that their ids are strange.
        submitWithBackpressureRetry(contestId, PERCENT_PLAYER, 2);
        order.add(PERCENT_PLAYER);
        submitWithBackpressureRetry(contestId, UNDERSCORE_PLAYER, 1);
        order.add(UNDERSCORE_PLAYER);

        boardOrder = List.copyOf(order);
    }

    // ---------------------------------------------------------------------- paging

    @Test
    @DisplayName("consecutive pages do not overlap and concatenate into one identical sequence")
    void consecutivePagesConcatenateIntoTheSameSequence() {
        LeaderboardPage first = service.getLeaderboardPage(contestId, 0, 25);
        LeaderboardPage second = service.getLeaderboardPage(contestId, 25, 25);
        LeaderboardPage third = service.getLeaderboardPage(contestId, 50, 25);
        LeaderboardPage fourth = service.getLeaderboardPage(contestId, 75, 25);

        assertTrue(Collections.disjoint(ids(first), ids(second)),
                "page 1 and page 2 must not both contain the same player");

        var stitched = new ArrayList<RankedEntry>();
        stitched.addAll(first.entries());
        stitched.addAll(second.entries());
        stitched.addAll(third.entries());
        stitched.addAll(fourth.entries());

        // The assertion that catches an OFFSET/rank off-by-one: four pages of 25 have to be
        // the same 100 rows, in the same order, carrying the same ranks, as one page of 100.
        // A boundary that skipped or repeated a row would show up here and nowhere else.
        assertEquals(service.getLeaderboardPage(contestId, 0, 100).entries(), stitched);
        assertEquals(boardOrder.subList(0, 100),
                stitched.stream().map(RankedEntry::userId).toList());
    }

    @Test
    @DisplayName("ranks are absolute, not counted from the top of each page")
    void ranksAreAbsoluteNotPerPage() {
        LeaderboardPage page = service.getLeaderboardPage(contestId, 25, 10);

        assertEquals(10, page.entries().size());
        assertEquals(26, page.entries().get(0).rank(), "the first row at offset 25 is rank 26");
        assertEquals(35, page.entries().get(9).rank());
        assertEquals(boardOrder.subList(25, 35), ids(page).stream().toList());
        // And the rank the page prints is the rank the player is told individually.
        for (RankedEntry entry : page.entries()) {
            assertEquals(entry, service.getMyRank(contestId, entry.userId()));
        }
    }

    @Test
    @DisplayName("total is the submitter count and hasMore is false only on the last page")
    void totalIsTheSubmitterCountAndHasMoreOnlyOnTheLastPage() {
        assertEquals(TOTAL_PLAYERS, service.submitterCount(contestId));

        assertTrue(service.getLeaderboardPage(contestId, 0, 50).hasMore());
        assertTrue(service.getLeaderboardPage(contestId, 50, 50).hasMore());

        LeaderboardPage last = service.getLeaderboardPage(contestId, 100, 50);
        assertEquals(TOTAL_PLAYERS - 100, last.entries().size(), "a short final page");
        assertFalse(last.hasMore(), "nothing follows the last player");
        assertEquals(TOTAL_PLAYERS, last.total(), "total is the whole board, not this page");

        // Walking the board start to finish must visit every player exactly once.
        assertEquals(boardOrder, pageThroughEverything(25).stream().map(RankedEntry::userId).toList());
    }

    @Test
    @DisplayName("an offset past the end is an empty page, not an error")
    void anOffsetPastTheEndIsAnEmptyPage() {
        LeaderboardPage beyond = service.getLeaderboardPage(contestId, 5_000, 10);

        assertEquals(List.of(), beyond.entries());
        assertFalse(beyond.hasMore(), "there is nothing after the end to fetch");
        assertEquals(5_000, beyond.offset());
        assertEquals(TOTAL_PLAYERS, beyond.total(), "the denominator survives an empty page");
    }

    @Test
    @DisplayName("a negative offset or a limit below 1 is INVALID_SUBMISSION")
    void offsetAndLimitOutOfRangeAreInvalidSubmissions() {
        assertEquals(RejectionReason.INVALID_SUBMISSION,
                assertThrows(LeaderboardException.class,
                        () -> service.getLeaderboardPage(contestId, -1, 10)).reason());
        assertEquals(RejectionReason.INVALID_SUBMISSION,
                assertThrows(LeaderboardException.class,
                        () -> service.getLeaderboardPage(contestId, 0, 0)).reason());
        assertEquals(RejectionReason.INVALID_SUBMISSION,
                assertThrows(LeaderboardException.class,
                        () -> service.getLeaderboardPage(contestId, 0, -5)).reason());
    }

    @Test
    @DisplayName("a limit above the configured maximum is clamped, not rejected")
    void aLimitAboveTheMaximumIsClampedNotRejected() {
        int max = config.maxLeaderboardLimit();
        LeaderboardPage page = service.getLeaderboardPage(contestId, 0, 10_000);

        // Clamping rather than rejecting: an unbounded caller-supplied limit is a free
        // full-contest scan for anyone who asks, but refusing it would break clients that
        // ask for "everything" and get a 400 for their trouble.
        assertEquals(max, page.limit(), "the page reports the limit actually applied");
        assertEquals(max, page.entries().size());
        assertTrue(page.hasMore(), "clamped, so there is still board left");
        assertEquals(boardOrder.subList(0, max), ids(page).stream().toList());
    }

    @Test
    @DisplayName("the final board pages identically to the live board it froze")
    void theFinalBoardPagesIdenticallyToTheLiveBoard() {
        // What players were looking at in the last second, read a page at a time.
        List<RankedEntry> live = pageThroughEverything(25);

        ageOutOfGrace();
        assertTrue(service.finaliseIfDue(contestId));
        // Finalisation already evicted the index; drop everything again so nothing below
        // can be answered from heap. These pages come out of contest_result.
        runtimes.evictAll();

        // Different table, different statement — PAGE_FINAL seeks on rank rather than
        // walking an OFFSET — so the sequences agreeing is a real claim, not a tautology.
        assertEquals(live, pageThroughEverything(25));
        assertEquals(boardOrder, live.stream().map(RankedEntry::userId).toList());

        LeaderboardPage midway = service.getLeaderboardPage(contestId, 25, 10);
        assertEquals(26, midway.entries().get(0).rank(), "stored ranks are absolute too");
        assertEquals(TOTAL_PLAYERS, midway.total());
        assertTrue(midway.hasMore());

        LeaderboardPage last = service.getLeaderboardPage(contestId, 100, 50);
        assertEquals(TOTAL_PLAYERS - 100, last.entries().size());
        assertFalse(last.hasMore());

        LeaderboardPage beyond = service.getLeaderboardPage(contestId, 5_000, 10);
        assertEquals(List.of(), beyond.entries());
        assertFalse(beyond.hasMore());
    }

    // --------------------------------------------------------------- neighbourhood

    @Test
    @DisplayName("a mid-pack player's neighbourhood is centred on them")
    void neighbourhoodIsCentredOnAMidPackPlayer() {
        String me = boardOrder.get(59);
        RankedEntry mine = service.getMyRank(contestId, me);
        assertEquals(60, mine.rank());

        LeaderboardPage around = service.getNeighbourhood(contestId, me, 5);

        assertEquals(11, around.entries().size(), "2 * window + 1 with room on both sides");
        assertEquals(54, around.offset(), "rank 60 is 1-based, offsets are 0-based");
        assertEquals(boardOrder.subList(54, 65), ids(around).stream().toList());
        // The player is in the middle of their own neighbourhood, carrying the same rank
        // getMyRank reports — the two views must never disagree about where someone sits.
        assertEquals(mine, around.entries().get(5));
        assertEquals(TOTAL_PLAYERS, around.total());
    }

    @Test
    @DisplayName("clamped at the top: rank 1 starts at rank 1, never at a negative offset")
    void neighbourhoodIsClampedAtTheTop() {
        String leader = boardOrder.get(0);
        LeaderboardPage around = service.getNeighbourhood(contestId, leader, 5);

        assertEquals(0, around.offset(), "an offset of rank - window - 1 would be -5 here");
        assertEquals(1, around.entries().get(0).rank());
        assertTrue(around.entries().size() <= 11, "never longer than 2 * window + 1");
        // The window above is truncated rather than shifted: the leader has nobody above
        // them, and the missing rows are not made up by taking extra from below the window.
        assertEquals(0, above(around, leader), "no player outranks rank 1");
        assertEquals(service.getMyRank(contestId, leader), around.entries().get(0));

        // Rank 2 sees exactly one player above it, not five borrowed from further down.
        LeaderboardPage runnerUp = service.getNeighbourhood(contestId, boardOrder.get(1), 5);
        assertEquals(0, runnerUp.offset());
        assertEquals(1, above(runnerUp, boardOrder.get(1)));
    }

    @Test
    @DisplayName("clamped at the bottom: the last player's neighbourhood just ends")
    void neighbourhoodIsClampedAtTheBottom() {
        String last = boardOrder.get(TOTAL_PLAYERS - 1);
        RankedEntry mine = service.getMyRank(contestId, last);
        assertEquals(TOTAL_PLAYERS, mine.rank());

        LeaderboardPage around = service.getNeighbourhood(contestId, last, 5);

        // Six rows, not eleven: there is no board below rank 122 to pad with, and the
        // window must not slide upwards to make up the count either.
        assertEquals(6, around.entries().size());
        assertEquals(TOTAL_PLAYERS - 6, around.offset());
        assertEquals(boardOrder.subList(TOTAL_PLAYERS - 6, TOTAL_PLAYERS),
                ids(around).stream().toList());
        assertEquals(mine, around.entries().get(around.entries().size() - 1));
        assertFalse(around.hasMore(), "the bottom of the board is the end of it");
    }

    @Test
    @DisplayName("a player who never submitted has no neighbourhood, live or final")
    void neighbourhoodOfANonSubmitterIsEntryNotFound() {
        // Rank is over submitters: a ghost is absent from the board, not last on it, so
        // there is no position to centre a window on.
        assertEquals(RejectionReason.ENTRY_NOT_FOUND,
                assertThrows(LeaderboardException.class,
                        () -> service.getNeighbourhood(contestId, "ghost", 5)).reason());

        ageOutOfGrace();
        assertTrue(service.finaliseIfDue(contestId));
        runtimes.evictAll();

        // Same answer from the stored standings, which is a different lookup entirely.
        assertEquals(RejectionReason.ENTRY_NOT_FOUND,
                assertThrows(LeaderboardException.class,
                        () -> service.getNeighbourhood(contestId, "ghost", 5)).reason());
    }

    @Test
    @DisplayName("window is clamped to 1..50 rather than rejected")
    void windowIsClampedToTheDocumentedRange() {
        String me = boardOrder.get(59);

        // Below the floor: a window of 0 or a negative one still returns the player plus
        // one either side, which is the smallest neighbourhood that says anything.
        LeaderboardPage tightest = service.getNeighbourhood(contestId, me, 1);
        assertEquals(3, tightest.entries().size());
        assertEquals(boardOrder.subList(58, 61), ids(tightest).stream().toList());
        assertEquals(tightest, service.getNeighbourhood(contestId, me, 0));
        assertEquals(tightest, service.getNeighbourhood(contestId, me, -3));

        // Above the ceiling: past ~50 either side this stops being context and becomes a
        // slower leaderboard, so 999 buys exactly what 50 does.
        LeaderboardPage widest = service.getNeighbourhood(contestId, me, 50);
        assertEquals(widest, service.getNeighbourhood(contestId, me, 999));
        assertEquals(widest, service.getNeighbourhood(contestId, me, Integer.MAX_VALUE));
        assertTrue(widest.entries().contains(service.getMyRank(contestId, me)));
    }

    // --------------------------------------------------------------------- search

    @Test
    @DisplayName("a prefix matches every player sharing it and nobody else")
    void prefixMatchesEveryoneSharingItAndNobodyElse() {
        List<RankedEntry> tens = service.searchPlayers(contestId, "player-01", 100);
        assertEquals(expectedMatches("player-01"), ids(tens),
                "player-010 through player-019, and nothing that merely contains the prefix");
        assertEquals(10, tens.size());

        List<RankedEntry> hundreds = service.searchPlayers(contestId, "player-1", 100);
        assertEquals(expectedMatches("player-1"), ids(hundreds));
        assertEquals(20, hundreds.size());

        // An exact id is just a prefix that happens to match one player.
        assertEquals(Set.of("player-042"), ids(service.searchPlayers(contestId, "player-042", 100)));
    }

    @Test
    @DisplayName("search results carry the same rank the board gives that player")
    void searchResultsCarryTheRankTheBoardGives() {
        List<RankedEntry> matches = service.searchPlayers(contestId, "player-01", 100);

        for (RankedEntry match : matches) {
            assertEquals(boardOrder.indexOf(match.userId()) + 1, match.rank());
            // Identical record, so score travels with the rank and neither is re-derived
            // differently on the search path than on the board path.
            assertEquals(match, service.getMyRank(contestId, match.userId()));
        }
        // Ordered like the leaderboard it belongs to, not like a database dump by id.
        assertEquals(matches.stream().map(RankedEntry::rank).sorted().toList(),
                matches.stream().map(RankedEntry::rank).toList());
    }

    @Test
    @DisplayName("a query matching nobody returns empty, not an error")
    void aQueryMatchingNothingIsEmpty() {
        assertEquals(List.of(), service.searchPlayers(contestId, "nobody-here", 20));
        // A prefix that exists only in the middle of an id is still a miss: this is a
        // prefix search, and saying so plainly beats a surprising substring match.
        assertEquals(List.of(), service.searchPlayers(contestId, "layer-0", 20));
    }

    @Test
    @DisplayName("a blank or null query is INVALID_SUBMISSION")
    void blankQueryIsInvalid() {
        // An empty prefix means "every player in the contest" — a full scan handed out to
        // anyone who clears the search box, so it is refused rather than served.
        assertEquals(RejectionReason.INVALID_SUBMISSION,
                assertThrows(LeaderboardException.class,
                        () -> service.searchPlayers(contestId, null, 20)).reason());
        assertEquals(RejectionReason.INVALID_SUBMISSION,
                assertThrows(LeaderboardException.class,
                        () -> service.searchPlayers(contestId, "", 20)).reason());
        assertEquals(RejectionReason.INVALID_SUBMISSION,
                assertThrows(LeaderboardException.class,
                        () -> service.searchPlayers(contestId, "   ", 20)).reason());
    }

    @Test
    @DisplayName("LIKE metacharacters are escaped, so '%' matches one player and not the contest")
    void likeMetacharactersAreNeutralised() {
        assertEquals(TOTAL_PLAYERS, service.submitterCount(contestId),
                "the count an unescaped '%' would wrongly return below");

        // Unescaped, this query is 'LIKE %%' — every player in the contest, and a full scan
        // to produce them. Escaped, it is a literal percent sign, which exactly one id starts with.
        assertEquals(Set.of(PERCENT_PLAYER), ids(service.searchPlayers(contestId, "%", 100)));
        // Unescaped, 'LIKE _%' matches every id of one character or more, which is all of them.
        assertEquals(Set.of(UNDERSCORE_PLAYER), ids(service.searchPlayers(contestId, "_", 100)));

        // The escape character itself has to be escaped, or this becomes a malformed pattern
        // rather than a search for ids starting with a backslash.
        assertEquals(List.of(), service.searchPlayers(contestId, "\\", 100));
        // A metacharacter anywhere in the prefix, not just at the front.
        assertEquals(List.of(), service.searchPlayers(contestId, "player-0%", 100));
        assertEquals(List.of(), service.searchPlayers(contestId, "player%", 100));
        assertEquals(List.of(), service.searchPlayers(contestId, "player_0", 100));
        // ...while the literal text of those same ids still matches.
        assertEquals(Set.of(PERCENT_PLAYER), ids(service.searchPlayers(contestId, "%wild", 100)));
    }

    @Test
    @DisplayName("search after finalisation reads stored ranks and agrees with the final board")
    void searchAfterFinalisationAgreesWithTheStoredRanks() {
        List<RankedEntry> live = service.searchPlayers(contestId, "player-1", 100);

        ageOutOfGrace();
        assertTrue(service.finaliseIfDue(contestId));
        // No in-heap index left to answer from: these ranks are columns in contest_result.
        runtimes.evictAll();

        List<RankedEntry> frozen = service.searchPlayers(contestId, "player-1", 100);
        assertEquals(live, frozen, "freezing the board must not reshuffle search results");

        for (RankedEntry match : frozen) {
            assertEquals(match, service.getMyRank(contestId, match.userId()));
            // And the stored rank really is this player's slot on the final board.
            assertEquals(match,
                    service.getLeaderboardPage(contestId, match.rank() - 1, 1).entries().get(0));
        }
        // Escaping is the store's job on both paths, so it has to survive the switch.
        assertEquals(Set.of(PERCENT_PLAYER), ids(service.searchPlayers(contestId, "%", 100)));
        assertEquals(List.of(), service.searchPlayers(contestId, "nobody-here", 100));
    }

    // ------------------------------------------------------------------- fixtures

    private static String player(int index) {
        return String.format("player-%03d", index);
    }

    /**
     * Walks the entire board {@code pageSize} rows at a time, checking on every page that
     * the envelope agrees with itself, and that {@code hasMore} goes false exactly once —
     * at the end, with every player seen.
     */
    private List<RankedEntry> pageThroughEverything(int pageSize) {
        var seen = new ArrayList<RankedEntry>(TOTAL_PLAYERS);
        int offset = 0;
        while (true) {
            LeaderboardPage page = service.getLeaderboardPage(contestId, offset, pageSize);
            assertEquals(offset, page.offset());
            assertEquals(pageSize, page.limit());
            assertEquals(TOTAL_PLAYERS, page.total(), "total is the submitter count on every page");
            seen.addAll(page.entries());
            if (!page.hasMore()) {
                assertEquals(TOTAL_PLAYERS, seen.size(),
                        "hasMore may only go false once the whole board has been handed out");
                return List.copyOf(seen);
            }
            assertEquals(pageSize, page.entries().size(), "a full page whenever more follows");
            offset += pageSize;
        }
    }

    /** How many rows in this slice sit above the named player. */
    private static int above(LeaderboardPage page, String userId) {
        int position = 0;
        for (RankedEntry entry : page.entries()) {
            if (entry.userId().equals(userId)) {
                return position;
            }
            position++;
        }
        throw new AssertionError("player '" + userId + "' is missing from their own neighbourhood");
    }

    /**
     * Every seeded id starting with this prefix, computed from the fixture rather than
     * asked of the code under test.
     */
    private Set<String> expectedMatches(String prefix) {
        return boardOrder.stream().filter(id -> id.startsWith(prefix)).collect(Collectors.toSet());
    }

    private static Set<String> ids(LeaderboardPage page) {
        return ids(page.entries());
    }

    private static Set<String> ids(List<RankedEntry> entries) {
        // A LinkedHashSet keeps order readable in failure messages while still comparing
        // as a set — and a duplicated row would shrink it, which is worth catching.
        var out = new LinkedHashSet<String>();
        for (RankedEntry entry : entries) {
            assertTrue(out.add(entry.userId()), "player '" + entry.userId() + "' appears twice");
        }
        return out;
    }

    /**
     * Drags the contest's window into the past so it is due for finalisation, instead of
     * sleeping through a real grace window. Only the window moves — {@code phase} stays
     * {@code 'OPEN'} — so finalisation still has to take its own lock and do its own work.
     */
    private void ageOutOfGrace() {
        Instant endsAt = clock.now().minusSeconds(600);
        executeUpdate("UPDATE contest SET starts_at = ?, ends_at = ? WHERE contest_id = ?",
                utc(endsAt.minusSeconds(600)), utc(endsAt), contestId);
    }

    private static OffsetDateTime utc(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
