package com.contest.leaderboard.controller;

import com.contest.leaderboard.config.Config;
import com.contest.leaderboard.dto.ApiError;
import com.contest.leaderboard.dto.ContestResponse;
import com.contest.leaderboard.dto.CreateContestRequest;
import com.contest.leaderboard.dto.HealthResponse;
import com.contest.leaderboard.dto.LeaderboardResponse;
import com.contest.leaderboard.dto.MyRankResponse;
import com.contest.leaderboard.dto.NeighbourhoodResponse;
import com.contest.leaderboard.dto.PlayerSearchResponse;
import com.contest.leaderboard.dto.SubmitScoreRequest;
import com.contest.leaderboard.exception.LeaderboardException;
import com.contest.leaderboard.exception.RejectionReason;
import com.contest.leaderboard.model.Contest;
import com.contest.leaderboard.model.RankedEntry;
import com.contest.leaderboard.service.LeaderboardService;
import com.contest.leaderboard.util.Json;
import com.contest.leaderboard.util.MonotonicClock;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * The HTTP surface: routing, DTO mapping and the error envelope. Nothing here decides
 * who outranks whom - an {@code if} about which score wins belongs in domain/.
 *
 * <p>Two rules earn their place from the review. Every failure leaves through one
 * envelope, {@code {"code","message"}}, whose code is the {@link RejectionReason} name,
 * so a client can branch on a stable token rather than on prose or a status code that
 * covers two reasons at once. And {@code limit} is clamped rather than trusted
 * (ARCHITECTURE-REVIEW.md F14): an unbounded limit is a one-request denial of service
 * against the read path that F2 already found to be the tightest budget in the system.
 */
public final class LeaderboardController {

    private static final Logger LOG = LoggerFactory.getLogger(LeaderboardController.class);

    private static final String JSON_CONTENT_TYPE = "application/json; charset=utf-8";
    private static final String HTML_CONTENT_TYPE = "text/html; charset=utf-8";
    private static final String INDEX_RESOURCE = "/web/index.html";
    private static final int DEFAULT_LIMIT = 10;
    private static final int DEFAULT_SEARCH_LIMIT = 20;
    private static final int DEFAULT_WINDOW = 5;
    private static final int MIN_WINDOW = 1;
    private static final int MAX_WINDOW = 50;
    private static final int DEFAULT_GRACE_SECONDS = 5;

    private final LeaderboardService service;
    private final MonotonicClock clock;
    private final Config config;

    /** The UI is a build artefact, not user data, so it is read once and held. */
    private volatile byte[] cachedIndexPage;

    public LeaderboardController(LeaderboardService service, MonotonicClock clock, Config config) {
        this.service = service;
        this.clock = clock;
        this.config = config;
    }

    public void register(HttpServer server) {
        // One context per top-level prefix, then dispatch on the split segments. The JDK
        // server matches contexts by longest prefix, so "/contests" also catches
        // "/contestsomething" - routeContests re-checks the first segment for that reason.
        server.createContext("/contests", exchange -> dispatch(exchange, this::routeContests));
        server.createContext("/healthz", exchange -> dispatch(exchange, this::routeHealth));
        server.createContext("/", exchange -> dispatch(exchange, this::routeRoot));
    }

    // ---------------------------------------------------------------- routing

    @FunctionalInterface
    private interface Route {
        void handle(HttpExchange exchange) throws IOException;
    }

    /**
     * The single funnel every request passes through: CORS, preflight, the two catch
     * clauses, and - the part that matters operationally - the {@code finally} that
     * closes the exchange. A leaked exchange holds its connection and its thread until
     * the client times out, so one uncaught path degrades the whole listener.
     */
    private void dispatch(HttpExchange exchange, Route route) {
        try {
            applyCors(exchange);
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                // Preflight: the headers are already set, so answer bodiless and stop.
                exchange.sendResponseHeaders(204, -1);
                return;
            }
            route.handle(exchange);
        } catch (LeaderboardException e) {
            writeQuietly(exchange, ex -> respondError(ex, e));
        } catch (Throwable t) {
            // An unexpected throwable is our bug, not the caller's: give the client an
            // opaque 500 and keep the diagnosis in the log where it belongs.
            LOG.error("unhandled failure serving {} {}", exchange.getRequestMethod(),
                    exchange.getRequestURI(), t);
            writeQuietly(exchange, ex -> respond(ex, 500, new ApiError("INTERNAL", "internal error")));
        } finally {
            exchange.close();
        }
    }

    private void routeContests(HttpExchange exchange) throws IOException {
        var segments = pathSegments(exchange);
        var method = exchange.getRequestMethod();

        // segments: [contests] | [contests,id] | [contests,id,scores|leaderboard|players|close]
        //         | [contests,id,rank,userId] | [contests,id,rank,userId,around]
        if (segments.isEmpty() || !"contests".equals(segments.get(0))) {
            notFound(exchange);
            return;
        }

        switch (segments.size()) {
            case 1 -> {
                switch (method) {
                    case "GET" -> respond(exchange, 200, listContests());
                    case "POST" -> respond(exchange, 201, createContest(exchange));
                    default -> methodNotAllowed(exchange, "GET, POST, OPTIONS");
                }
            }
            case 2 -> {
                var contestId = requirePathParam(segments.get(1), "contestId");
                if ("GET".equals(method)) {
                    respond(exchange, 200, toResponse(service.getContest(contestId)));
                } else {
                    methodNotAllowed(exchange, "GET, OPTIONS");
                }
            }
            case 3 -> {
                var contestId = requirePathParam(segments.get(1), "contestId");
                switch (segments.get(2)) {
                    case "scores" -> {
                        if ("POST".equals(method)) {
                            submitScore(exchange, contestId);
                        } else {
                            methodNotAllowed(exchange, "POST, OPTIONS");
                        }
                    }
                    case "leaderboard" -> {
                        if ("GET".equals(method)) {
                            respond(exchange, 200, leaderboard(exchange, contestId));
                        } else {
                            methodNotAllowed(exchange, "GET, OPTIONS");
                        }
                    }
                    case "players" -> {
                        if ("GET".equals(method)) {
                            respond(exchange, 200, searchPlayers(exchange, contestId));
                        } else {
                            methodNotAllowed(exchange, "GET, OPTIONS");
                        }
                    }
                    case "close" -> {
                        // POST, not DELETE: closing ends the contest early, it does not
                        // remove it - the contest and its standings outlive the call.
                        if ("POST".equals(method)) {
                            respond(exchange, 200, toResponse(service.closeContest(contestId)));
                        } else {
                            methodNotAllowed(exchange, "POST, OPTIONS");
                        }
                    }
                    default -> notFound(exchange);
                }
            }
            case 4 -> {
                if (!"rank".equals(segments.get(2))) {
                    notFound(exchange);
                    return;
                }
                var contestId = requirePathParam(segments.get(1), "contestId");
                var userId = requirePathParam(segments.get(3), "userId");
                if ("GET".equals(method)) {
                    respond(exchange, 200, myRank(contestId, userId));
                } else {
                    methodNotAllowed(exchange, "GET, OPTIONS");
                }
            }
            case 5 -> {
                if (!"rank".equals(segments.get(2)) || !"around".equals(segments.get(4))) {
                    notFound(exchange);
                    return;
                }
                var contestId = requirePathParam(segments.get(1), "contestId");
                var userId = requirePathParam(segments.get(3), "userId");
                if ("GET".equals(method)) {
                    respond(exchange, 200, neighbourhood(exchange, contestId, userId));
                } else {
                    methodNotAllowed(exchange, "GET, OPTIONS");
                }
            }
            default -> notFound(exchange);
        }
    }

    private void routeHealth(HttpExchange exchange) throws IOException {
        if (!"GET".equals(exchange.getRequestMethod())) {
            methodNotAllowed(exchange, "GET, OPTIONS");
            return;
        }
        // Deliberately shallow: this answers "is the listener alive", so it must not
        // touch the database. A health check that fails when Postgres blinks takes the
        // whole instance out of rotation for a fault the instance could have ridden out.
        respond(exchange, 200, new HealthResponse("ok"));
    }

    private void routeRoot(HttpExchange exchange) throws IOException {
        var segments = pathSegments(exchange);
        boolean isIndex = segments.isEmpty()
                || (segments.size() == 1 && "index.html".equals(segments.get(0)));
        if (!isIndex) {
            notFound(exchange);
            return;
        }
        if (!"GET".equals(exchange.getRequestMethod())) {
            methodNotAllowed(exchange, "GET, OPTIONS");
            return;
        }
        var page = indexPage();
        if (page == null) {
            LOG.warn("static UI missing from the classpath at {}", INDEX_RESOURCE);
            respond(exchange, 404, new ApiError("NOT_FOUND", "the web UI is not bundled in this build"));
            return;
        }
        respondBytes(exchange, 200, HTML_CONTENT_TYPE, page);
    }

    // ------------------------------------------------------------- operations

    private List<ContestResponse> listContests() {
        return service.listContests().stream().map(this::toResponse).toList();
    }

    private ContestResponse createContest(HttpExchange exchange) throws IOException {
        var request = readBody(exchange, CreateContestRequest.class);
        var contestId = required(request.contestId(), "contestId");
        var name = required(request.name(), "name");
        if (request.endsAt() == null) {
            throw LeaderboardException.invalid("endsAt is required");
        }
        // A missing startsAt means "starts now" - the common case for an ad-hoc contest.
        var startsAt = request.startsAt() != null ? request.startsAt() : clock.now();
        if (!request.endsAt().isAfter(startsAt)) {
            // Checked here so the domain's IllegalArgumentException, which would surface
            // as a 500, can never be reached by a caller's bad input.
            throw LeaderboardException.invalid("endsAt must be after startsAt");
        }
        int grace = request.graceWindowSeconds() != null
                ? request.graceWindowSeconds()
                : DEFAULT_GRACE_SECONDS;
        if (grace < 0) {
            throw LeaderboardException.invalid("graceWindowSeconds must not be negative");
        }
        return toResponse(service.createContest(contestId, name, startsAt, request.endsAt(), grace));
    }

    private void submitScore(HttpExchange exchange, String contestId) throws IOException {
        var request = readBody(exchange, SubmitScoreRequest.class);
        if (request.score() == null) {
            // Absent and zero are different submissions; boxing the field is what lets
            // us tell them apart instead of silently scoring the player 0.
            throw LeaderboardException.invalid("score is required");
        }
        service.submitScore(contestId, request.userId(), request.score(), request.effectiveAttemptTime());
        // 200 with no body, not 202: by the time we answer, the row is committed. A 202
        // would promise less than we actually deliver and invite clients to build a
        // reconciliation path for a durability gap that does not exist.
        respondEmpty(exchange, 200);
    }

    private LeaderboardResponse leaderboard(HttpExchange exchange, String contestId) {
        var contest = service.getContest(contestId);
        var query = exchange.getRequestURI().getRawQuery();
        int offset = intParam(query, "offset", 0);
        if (offset < 0) {
            throw LeaderboardException.invalid("offset must not be negative, got " + offset);
        }
        var page = service.getLeaderboardPage(contestId, offset, limitFrom(query, DEFAULT_LIMIT));
        var now = clock.now();
        // The page's own offset/limit are echoed rather than the requested ones: the
        // service may have clamped them, and a paginating client must page from what it
        // was actually served or it will skip or repeat rows.
        return new LeaderboardResponse(contestId, contest.phaseAt(now).name(), now,
                service.submitterCount(contestId), page.offset(), page.limit(), page.hasMore(),
                page.entries());
    }

    /**
     * The view a player at rank 47,231 actually wants. Rank and score are read back out of
     * the page rather than fetched separately, so the number shown and the row highlighted
     * come from one snapshot and cannot disagree.
     */
    private NeighbourhoodResponse neighbourhood(HttpExchange exchange, String contestId, String userId) {
        var contest = service.getContest(contestId);
        int requested = intParam(exchange.getRequestURI().getRawQuery(), "window", DEFAULT_WINDOW);
        int window = Math.min(Math.max(requested, MIN_WINDOW), MAX_WINDOW);
        var page = service.getNeighbourhood(contestId, userId, window);
        var self = page.entries().stream()
                .filter(entry -> userId.equals(entry.userId()))
                .findFirst()
                .orElseThrow(() -> new LeaderboardException(RejectionReason.ENTRY_NOT_FOUND,
                        "player '" + userId + "' has not submitted to contest '" + contestId + "'"));
        var now = clock.now();
        return new NeighbourhoodResponse(contestId, contest.phaseAt(now).name(), now, userId,
                self.rank(), self.score(), service.submitterCount(contestId), page.entries());
    }

    private PlayerSearchResponse searchPlayers(HttpExchange exchange, String contestId) {
        var contest = service.getContest(contestId);
        var query = exchange.getRequestURI().getRawQuery();
        // No default for q: an absent prefix would mean "match everything", which is a
        // full-table scan dressed up as a search.
        var prefix = required(stringParam(query, "q"), "q");
        var matches = service.searchPlayers(contestId, prefix, limitFrom(query, DEFAULT_SEARCH_LIMIT));
        return new PlayerSearchResponse(contestId, contest.phaseAt(clock.now()).name(), prefix,
                matches.size(), matches);
    }

    private MyRankResponse myRank(String contestId, String userId) {
        var contest = service.getContest(contestId);
        // Throws ENTRY_NOT_FOUND when the player has never submitted - the brief requires
        // that case to be distinguishable, and the original design had no answer for it
        // (ARCHITECTURE-REVIEW.md F6).
        var ranked = service.getMyRank(contestId, userId);
        // outOf is the number of players who have submitted, not the number registered:
        // rank is always over submitters, so "3 of 40" means 40 people have a score.
        return new MyRankResponse(ranked.userId(), ranked.score(), ranked.rank(),
                service.submitterCount(contestId), contest.phaseAt(clock.now()).name());
    }

    private ContestResponse toResponse(Contest contest) {
        // Phase is derived from the clock on every read rather than stored: only OPEN and
        // FINAL are durable, and a cached phase is a second source of truth that goes
        // stale exactly at the boundary where it matters.
        return new ContestResponse(contest.contestId(), contest.name(), contest.startsAt(),
                contest.endsAt(), contest.graceWindowSeconds(), contest.phaseAt(clock.now()).name(),
                service.submitterCount(contest.contestId()));
    }

    // ------------------------------------------------------------------- DTOs

    // ---------------------------------------------------------------- plumbing

    private <T> T readBody(HttpExchange exchange, Class<T> type) throws IOException {
        byte[] body;
        try (InputStream in = exchange.getRequestBody()) {
            body = in.readAllBytes();
        }
        if (body.length == 0) {
            throw LeaderboardException.invalid("a JSON request body is required");
        }
        var parsed = Json.read(body, type);
        if (parsed == null) {
            throw LeaderboardException.invalid("a JSON request body is required");
        }
        return parsed;
    }

    private int limitFrom(String rawQuery, int defaultLimit) {
        int limit = intParam(rawQuery, "limit", defaultLimit);
        if (limit < 1) {
            throw LeaderboardException.invalid("limit must be at least 1, got " + limit);
        }
        // Clamped, not rejected (F14): a caller asking for a million rows gets the biggest
        // page we are willing to build, and cannot use one request to sweep the table.
        return Math.min(limit, config.maxLeaderboardLimit());
    }

    /**
     * Absent or empty means "use the default"; present but unparseable is a 400 naming the
     * parameter. Falling back silently there would serve page 1 to a client that asked for
     * {@code offset=abc} and hide the client's bug behind a plausible-looking board.
     */
    private static int intParam(String rawQuery, String name, int defaultValue) {
        var raw = queryParam(rawQuery, name);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            throw LeaderboardException.invalid(name + " must be an integer, got '" + raw + "'");
        }
    }

    /** Decoded and trimmed, with blank folded to null so callers need one absence check. */
    private static String stringParam(String rawQuery, String name) {
        var raw = queryParam(rawQuery, name);
        if (raw == null) {
            return null;
        }
        var trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /**
     * Segments of the raw path, each decoded individually. Decoding the whole path first
     * would let a userId containing an encoded slash split into two segments and route
     * somewhere it should not.
     */
    private static List<String> pathSegments(HttpExchange exchange) {
        var raw = exchange.getRequestURI().getRawPath();
        var out = new ArrayList<String>(4);
        for (var part : raw.split("/")) {
            if (!part.isEmpty()) {
                out.add(decodeSegment(part));
            }
        }
        return out;
    }

    private static String decodeSegment(String segment) {
        // URLDecoder implements form encoding, where '+' means space. In a path segment
        // '+' is a literal, so it is escaped before decoding to keep ids like "a+b" intact.
        return URLDecoder.decode(segment.replace("+", "%2B"), StandardCharsets.UTF_8);
    }

    private static String queryParam(String rawQuery, String name) {
        if (rawQuery == null || rawQuery.isEmpty()) {
            return null;
        }
        for (var pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            var key = eq < 0 ? pair : pair.substring(0, eq);
            if (name.equals(URLDecoder.decode(key, StandardCharsets.UTF_8))) {
                return eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    private static String requirePathParam(String value, String field) {
        if (value == null || value.isBlank()) {
            throw LeaderboardException.invalid(field + " path segment must not be blank");
        }
        return value;
    }

    private static String required(String value, String field) {
        if (value == null || value.isBlank()) {
            throw LeaderboardException.invalid(field + " is required");
        }
        return value;
    }

    private byte[] indexPage() {
        var cached = cachedIndexPage;
        if (cached != null) {
            return cached;
        }
        try (var in = LeaderboardController.class.getResourceAsStream(INDEX_RESOURCE)) {
            if (in == null) {
                return null;
            }
            cached = in.readAllBytes();
            cachedIndexPage = cached;
            return cached;
        } catch (IOException e) {
            LOG.warn("could not read {}", INDEX_RESOURCE, e);
            return null;
        }
    }

    // --------------------------------------------------------------- responses

    private void respond(HttpExchange exchange, int status, Object body) throws IOException {
        respondBytes(exchange, status, JSON_CONTENT_TYPE, Json.write(body));
    }

    private void respondBytes(HttpExchange exchange, int status, String contentType, byte[] payload)
            throws IOException {
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, payload.length);
        try (var out = exchange.getResponseBody()) {
            out.write(payload);
        }
    }

    /** A bodiless success. -1 means "no content at all", which is what the contract asks for. */
    private void respondEmpty(HttpExchange exchange, int status) throws IOException {
        exchange.sendResponseHeaders(status, -1);
    }

    private void respondError(HttpExchange exchange, LeaderboardException e) throws IOException {
        int status = statusFor(e.reason());
        if (e.reason() == RejectionReason.STORE_UNAVAILABLE) {
            // The merge is idempotent, so a retry is safe and worth asking for. Must be set
            // before the headers are flushed by respond().
            exchange.getResponseHeaders().set("Retry-After", "1");
        }
        var message = e.getMessage() != null ? e.getMessage() : e.reason().name();
        respond(exchange, status, new ApiError(e.reason().name(), message));
    }

    private static int statusFor(RejectionReason reason) {
        return switch (reason) {
            case INVALID_SUBMISSION -> 400;
            case CONTEST_NOT_FOUND, ENTRY_NOT_FOUND -> 404;
            // 409, not 400: the request is well-formed, it is the contest's state that
            // refuses it - and for NOT_STARTED the same request will succeed later.
            case CONTEST_NOT_STARTED, CONTEST_CLOSED -> 409;
            case STORE_UNAVAILABLE -> 503;
        };
    }

    private void notFound(HttpExchange exchange) throws IOException {
        // No RejectionReason covers "there is no such route", and reusing CONTEST_NOT_FOUND
        // here would tell a client its contest had vanished when it merely mistyped a path.
        respond(exchange, 404, new ApiError("NOT_FOUND",
                "no route for " + exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath()));
    }

    private void methodNotAllowed(HttpExchange exchange, String allow) throws IOException {
        exchange.getResponseHeaders().set("Allow", allow);
        respond(exchange, 405, new ApiError("METHOD_NOT_ALLOWED",
                exchange.getRequestMethod() + " is not allowed here; allowed: " + allow));
    }

    private static void applyCors(HttpExchange exchange) {
        // The UI is static and may be served from file:// or a different port in dev, so
        // the API has to be readable cross-origin. Safe here only because every endpoint
        // is unauthenticated and carries no cookies; adding auth means revisiting this.
        var headers = exchange.getResponseHeaders();
        headers.set("Access-Control-Allow-Origin", "*");
        headers.set("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
        headers.set("Access-Control-Allow-Headers", "Content-Type");
        headers.set("Access-Control-Max-Age", "600");
    }

    /**
     * Writing an error can itself fail - typically the client has already gone. There is
     * nowhere left to report that, and rethrowing would only skip the exchange close.
     */
    private void writeQuietly(HttpExchange exchange, Route write) {
        try {
            write.handle(exchange);
        } catch (IOException | RuntimeException suppressed) {
            LOG.debug("could not write error response for {}", exchange.getRequestURI(), suppressed);
        }
    }
}
