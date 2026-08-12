package com.contest.leaderboard.repository;

import com.contest.leaderboard.exception.LeaderboardException;
import com.contest.leaderboard.exception.RejectionReason;
import com.contest.leaderboard.model.Contest;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Reads and writes the {@code contest} row, and hands out the row locks that
 * make the submission freeze a database fact rather than an in-process belief.
 */
public final class ContestRepository {

    /** SQLState for unique_violation — the only way create() can lose a race. */
    private static final String UNIQUE_VIOLATION = "23505";

    private static final String COLUMNS =
            "contest_id, name, starts_at, ends_at, grace_window_seconds, phase, finalised_at";

    private final Database db;

    public ContestRepository(Database db) {
        this.db = db;
    }

    /**
     * The submit and finalise paths touch both repositories inside one transaction,
     * so the service layer has to own the connection rather than each repository
     * opening its own. Exposing the handle here is what lets it do that without
     * every caller having to thread a {@link Database} through separately.
     */
    public Database database() {
        return db;
    }

    private static final String INSERT_CONTEST = """
            INSERT INTO contest (contest_id, name, starts_at, ends_at,
                                 grace_window_seconds, phase, finalised_at)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            """;

    public Contest create(Contest contest) {
        return db.inTransaction(c -> create(c, contest));
    }

    /**
     * Creates a contest on a caller-owned connection, for when the insert has to share
     * a transaction with later work — seeding creates the contest and bulk-loads its
     * entries as one unit, so a failure part-way leaves no half-populated contest.
     */
    public Contest create(Connection c, Contest contest) throws SQLException {
        try (var ps = c.prepareStatement(INSERT_CONTEST)) {
            ps.setString(1, contest.contestId());
            ps.setString(2, contest.name());
            ps.setObject(3, utc(contest.startsAt()));
            ps.setObject(4, utc(contest.endsAt()));
            ps.setInt(5, contest.graceWindowSeconds());
            ps.setString(6, contest.finalised() ? "FINAL" : "OPEN");
            ps.setObject(7, utc(contest.finalisedAt()));
            ps.executeUpdate();
        } catch (SQLException e) {
            // A duplicate id is a caller error, not a store failure, so it must not
            // be swallowed by Database's blanket STORE_UNAVAILABLE mapping.
            if (UNIQUE_VIOLATION.equals(e.getSQLState())) {
                throw LeaderboardException.invalid(
                        "contest '" + contest.contestId() + "' already exists");
            }
            throw e;
        }
        return contest;
    }

    public Optional<Contest> find(String contestId) {
        var sql = "SELECT " + COLUMNS + " FROM contest WHERE contest_id = ?";
        return db.withConnection(c -> {
            try (var ps = c.prepareStatement(sql)) {
                ps.setString(1, contestId);
                return firstRow(ps);
            }
        });
    }

    public List<Contest> findAll() {
        var sql = "SELECT " + COLUMNS + " FROM contest ORDER BY starts_at DESC, contest_id ASC";
        return db.withConnection(c -> {
            try (var ps = c.prepareStatement(sql); var rs = ps.executeQuery()) {
                return readAll(rs);
            }
        });
    }

    /**
     * Takes a share lock on the contest row; the caller must already be in a transaction.
     *
     * <p>This is the readers/writer barrier that enforces the freeze in the database
     * (ARCHITECTURE-REVIEW F3). Every submitter takes {@code FOR SHARE}, and share locks
     * do not conflict with one another, so submitters never serialise against each other —
     * the write path stays as parallel as Postgres group commit allows. Finalisation takes
     * {@code FOR UPDATE} on the same row, which conflicts with every share lock: it waits
     * for all in-flight submitters to commit, and any submitter arriving afterwards blocks
     * until finalisation commits and then sees {@code phase = 'FINAL'}. No submission can
     * straddle the barrier, and no in-process phase cache has to be trusted to be current.
     */
    public Optional<Contest> lockShared(Connection c, String contestId) {
        return lock(c, contestId, "FOR SHARE");
    }

    /** The exclusive side of the barrier documented on {@link #lockShared}. */
    public Optional<Contest> lockExclusive(Connection c, String contestId) {
        return lock(c, contestId, "FOR UPDATE");
    }

    private Optional<Contest> lock(Connection c, String contestId, String mode) {
        var sql = "SELECT " + COLUMNS + " FROM contest WHERE contest_id = ? " + mode;
        try (var ps = c.prepareStatement(sql)) {
            ps.setString(1, contestId);
            return firstRow(ps);
        } catch (SQLException e) {
            // Includes lock timeouts and deadlock victims: transient, so the caller
            // should retry rather than be told the contest is broken.
            throw new LeaderboardException(RejectionReason.STORE_UNAVAILABLE,
                    "could not lock contest '" + contestId + "'", e);
        }
    }

    /**
     * Flips the one durable lifecycle transition. Runs on the caller's connection so it
     * commits with the final standings — a crash rolls both back and recovery re-runs them.
     */
    public void markFinal(Connection c, String contestId, Instant finalisedAt) {
        var sql = "UPDATE contest SET phase = 'FINAL', finalised_at = ? WHERE contest_id = ?";
        try (var ps = c.prepareStatement(sql)) {
            ps.setObject(1, utc(finalisedAt));
            ps.setString(2, contestId);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new LeaderboardException(RejectionReason.STORE_UNAVAILABLE,
                    "could not finalise contest '" + contestId + "'", e);
        }
    }

    /**
     * Brings the deadline forward so an operator can end a contest on demand: the contest
     * drops into GRACE immediately and the lifecycle scheduler finalises it as usual.
     *
     * <p>Runs on the caller's connection because the update must share the transaction that
     * holds {@code FOR UPDATE} on the row (see {@link #lockShared}). Opening its own
     * connection would leave a gap between the lock and the write in which a submitter
     * could commit under the old deadline and land in a contest already declared over.
     */
    public void updateEndsAt(Connection c, String contestId, Instant endsAt) throws SQLException {
        var sql = "UPDATE contest SET ends_at = ? WHERE contest_id = ?";
        try (var ps = c.prepareStatement(sql)) {
            ps.setObject(1, utc(endsAt));
            ps.setString(2, contestId);
            ps.executeUpdate();
        }
    }

    /**
     * Contests past their grace window that still owe a final result — the work list for
     * startup recovery and for the lifecycle scheduler. The deadline is computed in SQL so
     * it uses each contest's own grace window rather than a client-side guess.
     */
    public List<Contest> findAwaitingFinalisation(Instant now) {
        var sql = "SELECT " + COLUMNS + """
                 FROM contest
                 WHERE phase = 'OPEN'
                   AND ? > ends_at + make_interval(secs => grace_window_seconds)
                 ORDER BY ends_at ASC
                """;
        return db.withConnection(c -> {
            try (var ps = c.prepareStatement(sql)) {
                ps.setObject(1, utc(now));
                try (var rs = ps.executeQuery()) {
                    return readAll(rs);
                }
            }
        });
    }

    private static Optional<Contest> firstRow(PreparedStatement ps) throws SQLException {
        try (var rs = ps.executeQuery()) {
            return rs.next() ? Optional.of(map(rs)) : Optional.empty();
        }
    }

    private static List<Contest> readAll(ResultSet rs) throws SQLException {
        var out = new ArrayList<Contest>();
        while (rs.next()) {
            out.add(map(rs));
        }
        return out;
    }

    private static Contest map(ResultSet rs) throws SQLException {
        var phase = rs.getString("phase");
        if (phase == null) {
            throw new LeaderboardException(RejectionReason.STORE_UNAVAILABLE,
                    "contest row has no phase");
        }
        return new Contest(
                rs.getString("contest_id"),
                rs.getString("name"),
                instant(rs, "starts_at"),
                instant(rs, "ends_at"),
                rs.getInt("grace_window_seconds"),
                "FINAL".equals(phase),
                instant(rs, "finalised_at"));
    }

    // getTimestamp() would reinterpret the value through the JVM default zone; the
    // OffsetDateTime path keeps the instant the database actually stored.
    private static Instant instant(ResultSet rs, String column) throws SQLException {
        var value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
