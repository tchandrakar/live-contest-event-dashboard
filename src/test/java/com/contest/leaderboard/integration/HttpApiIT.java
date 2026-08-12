package com.contest.leaderboard.integration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.contest.leaderboard.config.Config;
import com.contest.leaderboard.controller.HttpApi;
import com.contest.leaderboard.controller.LeaderboardController;
import com.contest.leaderboard.dto.ContestResponse;
import com.contest.leaderboard.dto.CreateContestRequest;
import com.contest.leaderboard.dto.LeaderboardResponse;
import com.contest.leaderboard.dto.MyRankResponse;
import com.contest.leaderboard.dto.NeighbourhoodResponse;
import com.contest.leaderboard.dto.PlayerSearchResponse;
import com.contest.leaderboard.dto.SubmitScoreRequest;
import com.contest.leaderboard.exception.LeaderboardException;
import com.contest.leaderboard.exception.RejectionReason;
import com.contest.leaderboard.model.Entry;
import com.contest.leaderboard.model.RankedEntry;
import com.contest.leaderboard.util.Json;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The HTTP surface itself, driven over a real socket.
 *
 * <p>Every other test in this suite calls {@link com.contest.leaderboard.service.LeaderboardService}
 * directly, which leaves the whole edge unverified: routing, status codes, the error envelope,
 * URL decoding and the JSON field names clients actually bind to. Those are a contract with
 * people outside this repository, and none of them are exercised by a service-level call.
 *
 * <p>So the server is started for real on an ephemeral port and driven with
 * {@link HttpClient}. Two consequences are deliberate. Assertions are on parsed JSON rather
 * than on response text, because asserting on a raw string turns every harmless formatting
 * change into a failure while missing a renamed field. And the shape tests <em>also</em> check
 * the raw key set: {@code Json.MAPPER} has {@code FAIL_ON_UNKNOWN_PROPERTIES} disabled, so
 * binding a response to its DTO would silently leave a renamed field at its default and pass.
 */
class HttpApiIT extends PostgresIntegrationTest {

    private static final AtomicInteger SEQUENCE = new AtomicInteger();

    /**
     * Pinned to HTTP/1.1: the JDK's server speaks nothing else, and the client's default
     * would spend an h2c upgrade attempt on every connection to be told so.
     */
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    private HttpApi api;
    private String baseUrl;

    @BeforeEach
    void startServer() {
        // httpPort 0 asks the OS for a free port, so the suite cannot collide with a
        // developer's running instance or with a parallel test JVM.
        Config httpConfig = new Config(config.jdbcUrl(), config.dbUser(), config.dbPassword(),
                config.poolSize(), 0, config.topNCacheTtlSeconds(), config.maxLeaderboardLimit(),
                config.lifecycleTickSeconds(), false, config.seedContestId(), config.seedParticipants());

        api = new HttpApi(new LeaderboardController(service, clock, httpConfig), httpConfig);
        api.start();
        baseUrl = "http://localhost:" + api.port();
    }

    @AfterEach
    void stopServer() {
        if (api != null) {
            api.close();
        }
    }

    // ------------------------------------------------------------------ contests

    @Test
    @DisplayName("POST /contests answers 201 with the created contest; the same id twice is 400")
    void createContestReturns201AndRejectsADuplicateId() {
        String id = freshId();
        Instant startsAt = millis(clock.now().minusSeconds(60));
        Instant endsAt = millis(clock.now().plusSeconds(600));

        var response = post("/contests",
                new CreateContestRequest(id, "HTTP API", startsAt, endsAt, 5));

        assertEquals(201, response.statusCode(), "creation is a 201, not a 200");
        assertEquals(Set.of("contestId", "name", "startsAt", "endsAt", "graceWindowSeconds",
                "phase", "submitterCount"), json(response).keySet());

        var created = body(response, ContestResponse.class);
        assertEquals(id, created.contestId());
        assertEquals("HTTP API", created.name());
        // The instants survive the ISO-8601 round trip unchanged — clients parse these.
        assertEquals(startsAt, created.startsAt());
        assertEquals(endsAt, created.endsAt());
        assertEquals(5, created.graceWindowSeconds());
        assertEquals("RUNNING", created.phase());
        assertEquals(0, created.submitterCount());

        var duplicate = post("/contests",
                new CreateContestRequest(id, "Same id", startsAt, endsAt, 5));
        // A unique-violation is the caller's mistake, so it must not surface as the 503 the
        // store's blanket failure mapping would otherwise produce.
        assertEquals(400, duplicate.statusCode());
        assertEquals(RejectionReason.INVALID_SUBMISSION.name(), errorCode(duplicate));
    }

    @Test
    @DisplayName("POST /contests/{id}/scores answers 200 with no body at all")
    void submitAnswers200WithAnEmptyBody() {
        String id = runningContest().contestId();

        var response = post("/contests/" + id + "/scores",
                new SubmitScoreRequest("alice", 900, null, null));

        // 200, not 202: the row is committed before we answer, and a 202 would invite
        // clients to build a reconciliation path for a durability gap that does not exist.
        assertEquals(200, response.statusCode());
        assertEquals(0, response.body().length, "a submission carries no payload back");

        assertEquals(new RankedEntry("alice", 900, 1), service.getMyRank(id, "alice"));
    }

    @Test
    @DisplayName("a re-submission that is not an improvement is still 200 and moves nothing")
    void aWorseResubmissionIsAcceptedAndIgnored() {
        String id = runningContest().contestId();
        submit(id, "alice", 900);
        submit(id, "bob", 800);

        var worse = post("/contests/" + id + "/scores",
                new SubmitScoreRequest("alice", 100, null, null));

        // Absorbed, not rejected: that is the whole duplicate-delivery story, and a client
        // retrying a request it is unsure about must not be told it failed.
        assertEquals(200, worse.statusCode());
        assertEquals(0, worse.body().length);

        var board = body(get("/contests/" + id + "/leaderboard"), LeaderboardResponse.class);
        assertEquals(List.of(new RankedEntry("alice", 900, 1), new RankedEntry("bob", 800, 2)),
                board.entries());
        assertEquals(2, board.submitterCount());
    }

    // --------------------------------------------------------------- leaderboard

    @Test
    @DisplayName("GET /contests/{id}/leaderboard returns the documented shape")
    void leaderboardReturnsTheDocumentedShape() {
        String id = boardOf(3);

        var response = get("/contests/" + id + "/leaderboard");

        assertEquals(200, response.statusCode());
        // Checked against the raw JSON, not the bound record: a renamed field would bind to
        // its default and every assertion below would still pass.
        assertEquals(Set.of("contestId", "phase", "computedAt", "submitterCount",
                "offset", "limit", "hasMore", "entries"), json(response).keySet());

        var board = body(response, LeaderboardResponse.class);
        assertEquals(id, board.contestId());
        assertEquals("RUNNING", board.phase());
        assertNotNull(board.computedAt(), "clients show freshness rather than claiming live");
        assertEquals(3, board.submitterCount());
        assertEquals(0, board.offset(), "offset defaults to 0");
        assertEquals(10, board.limit(), "limit defaults to 10");
        assertFalse(board.hasMore(), "three of three is the whole board");
        assertEquals(List.of("player-01", "player-02", "player-03"), userIds(board.entries()));
        assertEquals(List.of(1, 2, 3), ranks(board.entries()));
    }

    @Test
    @DisplayName("the leaderboard honours ?limit and ?offset, clamps the limit and refuses a negative offset")
    void leaderboardPagesThroughTheBoard() {
        String id = boardOf(5);

        var first = body(get("/contests/" + id + "/leaderboard?limit=2"), LeaderboardResponse.class);
        assertEquals(0, first.offset());
        assertEquals(2, first.limit());
        assertEquals(List.of(1, 2), ranks(first.entries()));
        assertTrue(first.hasMore());

        var second = body(get("/contests/" + id + "/leaderboard?limit=2&offset=2"), LeaderboardResponse.class);
        assertEquals(2, second.offset());
        assertEquals(List.of(3, 4), ranks(second.entries()));
        assertEquals(List.of("player-03", "player-04"), userIds(second.entries()));
        assertTrue(second.hasMore());

        var last = body(get("/contests/" + id + "/leaderboard?limit=2&offset=4"), LeaderboardResponse.class);
        assertEquals(List.of(5), ranks(last.entries()));
        assertFalse(last.hasMore(), "nothing follows the last row, so no Next button");

        // Past the end is an empty page, not an error — a client paging a shifting live board
        // will overrun it eventually and must not be handed a 404 for doing so.
        var past = body(get("/contests/" + id + "/leaderboard?offset=500"), LeaderboardResponse.class);
        assertEquals(List.of(), past.entries());
        assertFalse(past.hasMore());

        // Clamped rather than rejected: one request must not be able to sweep the table.
        var greedy = body(get("/contests/" + id + "/leaderboard?limit=100000"), LeaderboardResponse.class);
        assertEquals(config.maxLeaderboardLimit(), greedy.limit(),
                "the served limit is echoed, so a client pages from what it got");

        var negative = get("/contests/" + id + "/leaderboard?offset=-1");
        assertEquals(400, negative.statusCode());
        assertEquals(RejectionReason.INVALID_SUBMISSION.name(), errorCode(negative));

        var unparseable = get("/contests/" + id + "/leaderboard?limit=abc");
        assertEquals(400, unparseable.statusCode(), "a silent fallback would hide the client's bug");
        assertEquals(RejectionReason.INVALID_SUBMISSION.name(), errorCode(unparseable));
    }

    // ---------------------------------------------------------------- one player

    @Test
    @DisplayName("GET /contests/{id}/rank/{userId} returns rank, score, outOf and phase")
    void myRankReturnsThePlayersStanding() {
        String id = boardOf(4);

        var response = get("/contests/" + id + "/rank/player-03");

        assertEquals(200, response.statusCode());
        assertEquals(Set.of("userId", "score", "rank", "outOf", "phase"), json(response).keySet());

        var mine = body(response, MyRankResponse.class);
        assertEquals("player-03", mine.userId());
        assertEquals(scoreAt(3), mine.score());
        assertEquals(3, mine.rank());
        // outOf counts submitters, not registrations: "3 of 4" means four people have a score.
        assertEquals(4, mine.outOf());
        assertEquals("RUNNING", mine.phase());
    }

    @Test
    @DisplayName("a player who never submitted is 404 ENTRY_NOT_FOUND, not rank last")
    void anUnknownPlayerIs404() {
        String id = boardOf(2);

        var domain = assertThrows(LeaderboardException.class, () -> service.getMyRank(id, "ghost"));
        assertEquals(RejectionReason.ENTRY_NOT_FOUND, domain.reason());

        var response = get("/contests/" + id + "/rank/ghost");
        assertEquals(404, response.statusCode());
        // The envelope code is the reason's own name — that is the whole point of the mapping.
        assertEquals(domain.reason().name(), errorCode(response));
    }

    @Test
    @DisplayName("GET .../rank/{userId}/around returns the slice centred on the player")
    void aroundReturnsACentredSlice() {
        String id = boardOf(7);

        var response = get("/contests/" + id + "/rank/player-04/around?window=2");

        assertEquals(200, response.statusCode());
        assertEquals(Set.of("contestId", "phase", "computedAt", "userId", "rank", "score",
                "outOf", "entries"), json(response).keySet());

        var around = body(response, NeighbourhoodResponse.class);
        assertEquals(id, around.contestId());
        assertEquals("RUNNING", around.phase());
        assertEquals("player-04", around.userId());
        assertEquals(4, around.rank());
        assertEquals(scoreAt(4), around.score());
        assertEquals(7, around.outOf());
        assertEquals(List.of(2, 3, 4, 5, 6), ranks(around.entries()), "two either side of rank 4");
        assertEquals("player-04", around.entries().get(2).userId(), "and the player is in the middle");

        // At the top the window is truncated rather than shifted: rank 1 shows nobody above,
        // not five players pulled up from below.
        var top = body(get("/contests/" + id + "/rank/player-01/around?window=2"),
                NeighbourhoodResponse.class);
        assertEquals(1, top.rank());
        assertEquals(List.of(1, 2, 3, 4, 5), ranks(top.entries()));
        assertEquals("player-01", top.entries().get(0).userId());
    }

    // -------------------------------------------------------------------- search

    @Test
    @DisplayName("GET /contests/{id}/players?q matches a prefix; a missing or blank q is 400")
    void playerSearchMatchesAPrefix() {
        String id = boardOf(5);
        submit(id, "zebra-9", 5);

        var response = get("/contests/" + id + "/players?q=player-0");

        assertEquals(200, response.statusCode());
        assertEquals(Set.of("contestId", "phase", "query", "matches", "entries"),
                json(response).keySet());

        var found = body(response, PlayerSearchResponse.class);
        assertEquals(id, found.contestId());
        assertEquals("RUNNING", found.phase());
        assertEquals("player-0", found.query(), "the prefix is echoed for the client's own display");
        assertEquals(5, found.matches());
        assertEquals(found.entries().size(), found.matches(), "matches counts what was returned");
        // Sorted by rank, so search output reads like the board it belongs to.
        assertEquals(List.of(1, 2, 3, 4, 5), ranks(found.entries()));

        var single = body(get("/contests/" + id + "/players?q=zebra"), PlayerSearchResponse.class);
        assertEquals(List.of("zebra-9"), userIds(single.entries()));

        var none = body(get("/contests/" + id + "/players?q=nobody"), PlayerSearchResponse.class);
        assertEquals(0, none.matches(), "no match is an empty result, not a 404");

        // No default for q: an absent prefix would mean "match everything", which is a
        // full-table scan dressed up as a search.
        var missing = get("/contests/" + id + "/players");
        assertEquals(400, missing.statusCode());
        assertEquals(RejectionReason.INVALID_SUBMISSION.name(), errorCode(missing));

        var blank = get("/contests/" + id + "/players?q=%20%20");
        assertEquals(400, blank.statusCode());
        assertEquals(RejectionReason.INVALID_SUBMISSION.name(), errorCode(blank));
    }

    // --------------------------------------------------------------------- close

    @Test
    @DisplayName("POST /contests/{id}/close ends the window now and drops the contest into GRACE")
    void closeMovesTheContestOutOfRunning() {
        ContestResponse contest = runningContest();
        String id = contest.contestId();
        submit(id, "alice", 900);

        var response = post("/contests/" + id + "/close");

        assertEquals(200, response.statusCode());
        var closed = body(response, ContestResponse.class);
        assertEquals("GRACE", closed.phase(), "closed, not yet final — grace still owes in-flight attempts");
        assertTrue(closed.endsAt().isBefore(contest.endsAt()), "the deadline moved to now");
        assertEquals(1, closed.submitterCount(), "closing keeps the standings it collected");

        // The phase is derived on every read, so a fresh GET agrees rather than serving a
        // cached RUNNING.
        assertEquals("GRACE", body(get("/contests/" + id), ContestResponse.class).phase());

        // And the door is shut: an attempt made after the new deadline is refused, which is
        // what "out of RUNNING" means to a submitter.
        var late = post("/contests/" + id + "/scores", new SubmitScoreRequest("bob", 1000, null, null));
        assertEquals(409, late.statusCode(), "well-formed request, refused by the contest's state");
        assertEquals(RejectionReason.CONTEST_CLOSED.name(), errorCode(late));
    }

    @Test
    @DisplayName("closing an already-final contest is 409 CONTEST_CLOSED")
    void closingAFinalisedContestIsRejected() {
        // No grace window, so the contest is due for finalisation the instant it is closed.
        String id = runningContest(0).contestId();
        assertEquals(200, post("/contests/" + id + "/close").statusCode());
        assertTrue(service.finaliseIfDue(id), "past a zero-length grace window immediately");
        assertEquals("FINAL", body(get("/contests/" + id), ContestResponse.class).phase());

        var again = post("/contests/" + id + "/close");

        assertEquals(409, again.statusCode());
        assertEquals(RejectionReason.CONTEST_CLOSED.name(), errorCode(again));
    }

    // -------------------------------------------------------------------- errors

    @Test
    @DisplayName("an unknown contest is 404 CONTEST_NOT_FOUND on every read")
    void unknownContestIs404() {
        var domain = assertThrows(LeaderboardException.class, () -> service.getContest("no-such-contest"));
        assertEquals(RejectionReason.CONTEST_NOT_FOUND, domain.reason());

        for (String path : List.of("/contests/no-such-contest",
                "/contests/no-such-contest/leaderboard",
                "/contests/no-such-contest/rank/alice",
                "/contests/no-such-contest/players?q=a")) {
            var response = get(path);
            assertEquals(404, response.statusCode(), path);
            assertEquals(domain.reason().name(), errorCode(response), path);
        }
    }

    @Test
    @DisplayName("an unrouted path is 404 and a wrong method on a real path is 405 with Allow")
    void routingRejectionsAreDistinguishable() {
        String id = runningContest().contestId();

        var unrouted = get("/no/such/route");
        assertEquals(404, unrouted.statusCode());
        // Deliberately not CONTEST_NOT_FOUND: a mistyped path has not lost anyone's contest.
        assertEquals("NOT_FOUND", errorCode(unrouted));

        var wrongMethod = get("/contests/" + id + "/scores");
        assertEquals(405, wrongMethod.statusCode());
        // Without Allow a client cannot tell which verb to retry with, which is the only
        // thing that makes a 405 more useful than a 404.
        assertTrue(wrongMethod.headers().firstValue("Allow").orElse("").contains("POST"),
                "405 must name the allowed methods");
        errorCode(wrongMethod);

        var wrongMethodOnHealth = post("/healthz");
        assertEquals(405, wrongMethodOnHealth.statusCode());
        assertTrue(wrongMethodOnHealth.headers().firstValue("Allow").orElse("").contains("GET"));
    }

    @Test
    @DisplayName("a malformed JSON body is 400 INVALID_SUBMISSION, never a 500")
    void malformedJsonIs400() {
        String id = runningContest().contestId();

        var truncated = postRaw("/contests/" + id + "/scores", "{\"userId\":\"alice\",\"score\":");
        assertEquals(400, truncated.statusCode(), "an unparseable body is the caller's mistake");
        assertEquals(RejectionReason.INVALID_SUBMISSION.name(), errorCode(truncated));

        var empty = postRaw("/contests/" + id + "/scores", "");
        assertEquals(400, empty.statusCode());
        assertEquals(RejectionReason.INVALID_SUBMISSION.name(), errorCode(empty));

        // Parseable but incomplete: absent and zero are different submissions, so a missing
        // score must not be silently scored 0.
        var noScore = postRaw("/contests/" + id + "/scores", "{\"userId\":\"alice\"}");
        assertEquals(400, noScore.statusCode());
        assertEquals(RejectionReason.INVALID_SUBMISSION.name(), errorCode(noScore));
    }

    @Test
    @DisplayName("an out-of-range score is 400 and the envelope always carries code and message")
    void outOfRangeScoreIs400() {
        String id = runningContest().contestId();

        var domain = assertThrows(LeaderboardException.class,
                () -> service.submitScore(id, "alice", Entry.MAX_SCORE + 1, null));
        assertEquals(RejectionReason.INVALID_SUBMISSION, domain.reason());

        var tooHigh = post("/contests/" + id + "/scores",
                new SubmitScoreRequest("alice", Entry.MAX_SCORE + 1, null, null));
        assertEquals(400, tooHigh.statusCode());
        assertEquals(domain.reason().name(), errorCode(tooHigh));
        // The message is for a human reading a log, so it has to name the bound that was broken.
        assertTrue(String.valueOf(json(tooHigh).get("message")).contains(String.valueOf(Entry.MAX_SCORE)));

        var negative = post("/contests/" + id + "/scores",
                new SubmitScoreRequest("alice", Entry.MIN_SCORE - 1, null, null));
        assertEquals(400, negative.statusCode());
        assertEquals(RejectionReason.INVALID_SUBMISSION.name(), errorCode(negative));

        var blankUser = post("/contests/" + id + "/scores", new SubmitScoreRequest("  ", 10, null, null));
        assertEquals(400, blankUser.statusCode());
        assertEquals(RejectionReason.INVALID_SUBMISSION.name(), errorCode(blankUser));

        assertEquals(0, service.submitterCount(id), "nothing rejected may reach the board");
    }

    // --------------------------------------------------------- health and the UI

    @Test
    @DisplayName("GET /healthz is a shallow 200 and GET / serves the UI as text/html")
    void healthAndStaticUiAreServed() {
        var health = get("/healthz");
        assertEquals(200, health.statusCode());
        assertEquals(Map.of("status", "ok"), json(health));
        assertTrue(contentType(health).startsWith("application/json"));

        var page = get("/");
        assertEquals(200, page.statusCode());
        // A JSON content type here would make the browser download the UI instead of render it.
        assertTrue(contentType(page).startsWith("text/html"), () -> "got " + contentType(page));
        assertTrue(new String(page.body(), StandardCharsets.UTF_8).toLowerCase().contains("<html"),
                "the bundled UI, not an error page");
    }

    // ------------------------------------------------------------- path decoding

    @Test
    @DisplayName("a userId with an encoded slash or space round-trips through the path")
    void awkwardUserIdsSurviveThePath() {
        String id = runningContest().contestId();
        String slashed = "alpha/beta";
        String spaced = "gamma delta";
        submit(id, slashed, 900);
        submit(id, spaced, 800);

        // The slash is the dangerous one: decoding the whole path before splitting it would
        // turn this id into two segments and route the request somewhere else entirely.
        var slashedRank = get("/contests/" + id + "/rank/" + segment(slashed));
        assertEquals(200, slashedRank.statusCode(),
                "an encoded slash must stay inside one path segment");
        assertEquals(slashed, body(slashedRank, MyRankResponse.class).userId());
        assertEquals(1, body(slashedRank, MyRankResponse.class).rank());

        var spacedRank = get("/contests/" + id + "/rank/" + segment(spaced));
        assertEquals(200, spacedRank.statusCode());
        assertEquals(spaced, body(spacedRank, MyRankResponse.class).userId());

        // The five-segment route decodes its userId too, not just the short one.
        var around = body(get("/contests/" + id + "/rank/" + segment(slashed) + "/around?window=1"),
                NeighbourhoodResponse.class);
        assertEquals(slashed, around.userId());
        assertEquals(List.of(slashed, spaced), userIds(around.entries()));

        // '+' is a literal in a path segment, not a space, so an id containing one is its own id.
        submit(id, "e+f", 700);
        assertEquals("e+f", body(get("/contests/" + id + "/rank/" + segment("e+f")),
                MyRankResponse.class).userId());
    }

    // ------------------------------------------------------------------ fixtures

    private static String freshId() {
        return "http-" + SEQUENCE.incrementAndGet() + "-" + Long.toString(System.nanoTime(), 36);
    }

    private ContestResponse runningContest() {
        return runningContest(5);
    }

    /** A contest whose window is open right now, created over HTTP like a client would. */
    private ContestResponse runningContest(int graceSeconds) {
        var response = post("/contests", new CreateContestRequest(freshId(), "HTTP API",
                millis(clock.now().minusSeconds(60)), millis(clock.now().plusSeconds(600)),
                graceSeconds));
        assertEquals(201, response.statusCode(), () -> text(response));
        return body(response, ContestResponse.class);
    }

    /**
     * A board of {@code players} whose ids encode their ranks — player-01 is rank 1 — so an
     * assertion about ordering reads as the thing it is checking rather than as a lookup.
     */
    private String boardOf(int players) {
        String id = runningContest().contestId();
        for (int rank = 1; rank <= players; rank++) {
            submit(id, "player-%02d".formatted(rank), scoreAt(rank));
        }
        return id;
    }

    private static int scoreAt(int rank) {
        return 1000 - 10 * rank;
    }

    private void submit(String contestId, String userId, int score) {
        var response = post("/contests/" + contestId + "/scores",
                new SubmitScoreRequest(userId, score, null, null));
        assertEquals(200, response.statusCode(), () -> text(response));
    }

    /** Millisecond precision, so an instant asserted after a JSON round trip cannot fail on nanos. */
    private static Instant millis(Instant instant) {
        return instant.truncatedTo(ChronoUnit.MILLIS);
    }

    private static List<String> userIds(List<RankedEntry> entries) {
        return entries.stream().map(RankedEntry::userId).toList();
    }

    private static List<Integer> ranks(List<RankedEntry> entries) {
        return entries.stream().map(RankedEntry::rank).toList();
    }

    // ------------------------------------------------------------------- the wire

    private HttpResponse<byte[]> get(String path) {
        return send(request(path).GET().build());
    }

    private HttpResponse<byte[]> post(String path) {
        return send(request(path).POST(HttpRequest.BodyPublishers.noBody()).build());
    }

    private HttpResponse<byte[]> post(String path, Object body) {
        return postRaw(path, new String(Json.write(body), StandardCharsets.UTF_8));
    }

    /** Takes the body as text so a test can send something Jackson would never produce. */
    private HttpResponse<byte[]> postRaw(String path, String body) {
        return send(request(path)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build());
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create(baseUrl + path)).timeout(Duration.ofSeconds(10));
    }

    private static HttpResponse<byte[]> send(HttpRequest request) {
        try {
            return HTTP.send(request, HttpResponse.BodyHandlers.ofByteArray());
        } catch (IOException e) {
            throw new UncheckedIOException("failed calling " + request.uri(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted calling " + request.uri(), e);
        }
    }

    /**
     * Percent-encodes one path segment. {@link URLEncoder} implements form encoding, where a
     * space becomes '+'; in a path segment '+' is a literal, so it is rewritten to %20 here —
     * getting this wrong is exactly the bug the decoding test is looking for.
     */
    private static String segment(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static <T> T body(HttpResponse<byte[]> response, Class<T> type) {
        return Json.read(response.body(), type);
    }

    /** The response as a raw map, for asserting on field names rather than on bound values. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> json(HttpResponse<byte[]> response) {
        return Json.read(response.body(), Map.class);
    }

    /**
     * Asserts the error envelope itself and hands back the code. Every failing response,
     * whatever produced it, owes the client both fields: the code to branch on and a message
     * a human can act on. Routing that assertion through one helper means every error test
     * below checks the envelope without repeating it.
     */
    private static String errorCode(HttpResponse<byte[]> response) {
        var envelope = json(response);
        assertTrue(envelope.get("code") instanceof String code && !code.isBlank(),
                () -> "no usable code in " + envelope);
        assertTrue(envelope.get("message") instanceof String message && !message.isBlank(),
                () -> "no usable message in " + envelope);
        return String.valueOf(envelope.get("code"));
    }

    private static String contentType(HttpResponse<byte[]> response) {
        return response.headers().firstValue("Content-Type").orElse("");
    }

    /** Only for failure messages — assertions are on parsed JSON, never on the raw text. */
    private static String text(HttpResponse<byte[]> response) {
        return response.statusCode() + " " + new String(response.body(), StandardCharsets.UTF_8);
    }
}
