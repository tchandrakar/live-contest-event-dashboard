package com.contest.leaderboard.controller;

import com.contest.leaderboard.config.Config;
import com.contest.leaderboard.dto.ApiError;
import com.contest.leaderboard.exception.RejectionReason;
import com.contest.leaderboard.util.Json;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The embedded JDK HTTP server: socket, executor, and the two routes that are not part of the
 * contest API (health and the static UI). Everything else is owned by {@link LeaderboardController}.
 *
 * <p>ARCHITECTURE-REVIEW F10: a submit request blocks on JDBC for the whole write transaction —
 * FOR SHARE on the contest row, the conditional upsert, then commit — so by Little's Law the number
 * of simultaneously blocked request threads is arrival rate times that hold time, which the review
 * put at ~1,320 at the target load. On platform threads that is over a gigabyte of reserved stack
 * and a context-switch bill nobody budgeted, which is why the review calls the original design
 * unstartable. Virtual threads make one-thread-per-request affordable at that concurrency: a
 * carrier thread is released while the request parks on the socket read from Postgres, so blocking
 * JDBC stays legal and no handler has to be rewritten around callbacks or futures.
 */
public final class HttpApi implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(HttpApi.class);

    private static final String JSON = "application/json; charset=utf-8";
    private static final String HTML = "text/html; charset=utf-8";

    /** Deep enough that a burst of SYNs during a rollout queues rather than gets RST. */
    private static final int BACKLOG = 1024;

    /** Seconds handed to HttpServer.stop(): let in-flight exchanges finish, do not wait long. */
    private static final int STOP_GRACE_SECONDS = 1;

    private final HttpServer server;
    private final ExecutorService executor;

    /** Null when the UI is not on the classpath; that is a 404, never a startup failure. */
    private final byte[] indexHtml;

    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();

    public HttpApi(LeaderboardController controller, Config config) {
        try {
            this.server = HttpServer.create(new InetSocketAddress(config.httpPort()), BACKLOG);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot bind HTTP port " + config.httpPort(), e);
        }
        this.executor = Executors.newVirtualThreadPerTaskExecutor();
        this.server.setExecutor(executor);
        this.indexHtml = loadIndexHtml();

        // The contest routes go on first so that if the controller has claimed one of the paths
        // below itself, its version wins and startup still succeeds instead of dying on a
        // duplicate-context IllegalArgumentException.
        controller.register(server);
        addContext("/healthz", this::handleHealth);
        addContext("/index.html", this::handleStatic);
        // "/" is the JDK server's catch-all: every request no other context claimed lands here,
        // which makes this handler both the UI route and the unknown-route 404.
        addContext("/", this::handleStatic);
    }

    public void start() {
        if (started.compareAndSet(false, true)) {
            server.start();
        }
    }

    /** The actually bound port, so a test can ask for port 0 and still find the server. */
    public int port() {
        return server.getAddress().getPort();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        server.stop(STOP_GRACE_SECONDS);
        executor.shutdown();
        try {
            if (!executor.awaitTermination(2, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private void addContext(String path, HttpHandler handler) {
        try {
            server.createContext(path, handler);
        } catch (IllegalArgumentException alreadyClaimed) {
            LOG.debug("context {} already registered by the controller; leaving it alone", path);
        }
    }

    private void handleHealth(HttpExchange exchange) throws IOException {
        if (rejectNonGet(exchange)) {
            return;
        }
        // Liveness only: it deliberately does not touch the database, so a pool blip cannot get the
        // process killed by an orchestrator while it is still perfectly able to serve reads.
        respond(exchange, 200, JSON, Json.write(Map.of("status", "ok")));
    }

    private void handleStatic(HttpExchange exchange) throws IOException {
        var path = exchange.getRequestURI().getPath();
        if (!"/".equals(path) && !"/index.html".equals(path)) {
            // The envelope contract is a RejectionReason name, and CONTEST_NOT_FOUND is the one
            // that maps to 404; there is no separate route-level code.
            respondError(exchange, 404, RejectionReason.CONTEST_NOT_FOUND,
                    "no route for " + exchange.getRequestMethod() + " " + path);
            return;
        }
        if (rejectNonGet(exchange)) {
            return;
        }
        if (indexHtml == null) {
            respondError(exchange, 404, RejectionReason.CONTEST_NOT_FOUND, "web UI is not bundled in this build");
            return;
        }
        // The page polls the leaderboard, so a cached shell would pin users to a stale build.
        exchange.getResponseHeaders().set("Cache-Control", "no-cache");
        respond(exchange, 200, HTML, indexHtml);
    }

    private boolean rejectNonGet(HttpExchange exchange) throws IOException {
        if ("GET".equals(exchange.getRequestMethod())) {
            return false;
        }
        exchange.getResponseHeaders().set("Allow", "GET");
        respondError(exchange, 405, RejectionReason.INVALID_SUBMISSION,
                exchange.getRequestMethod() + " is not allowed on " + exchange.getRequestURI().getPath());
        return true;
    }

    private static void respondError(HttpExchange exchange, int status, RejectionReason reason, String message)
            throws IOException {
        respond(exchange, status, JSON, Json.write(new ApiError(reason.name(), message)));
    }

    private static void respond(HttpExchange exchange, int status, String contentType, byte[] body)
            throws IOException {
        try {
            exchange.getResponseHeaders().set("Content-Type", contentType);
            exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
            if (body.length > 0) {
                exchange.getResponseBody().write(body);
            }
        } finally {
            // Not closing leaks the connection and, with keep-alive, wedges the client.
            exchange.close();
        }
    }

    private static byte[] loadIndexHtml() {
        // Read once: the UI ships inside the jar, so it cannot change under a running process, and
        // re-reading it per request would put file I/O on the hot path of the busiest GET.
        try (var in = HttpApi.class.getResourceAsStream("/web/index.html")) {
            if (in == null) {
                LOG.warn("/web/index.html is not on the classpath; GET / will return 404");
                return null;
            }
            return in.readAllBytes();
        } catch (IOException e) {
            LOG.warn("failed to read /web/index.html; GET / will return 404", e);
            return null;
        }
    }
}
