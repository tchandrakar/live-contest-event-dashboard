package com.contest.leaderboard.repository;

import com.contest.leaderboard.exception.LeaderboardException;
import com.contest.leaderboard.exception.RejectionReason;
import com.contest.leaderboard.model.Entry;
import com.contest.leaderboard.model.RankIndex;
import com.contest.leaderboard.model.RankedEntry;
import com.contest.leaderboard.service.SubmissionGate;
import org.postgresql.copy.CopyManager;
import org.postgresql.core.BaseConnection;

import java.io.IOException;
import java.io.StringReader;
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
 * Every read and write of {@code contest_entry} and {@code contest_result}.
 *
 * <p>Two of these methods take a {@link Connection} rather than opening their own.
 * That is deliberate and it is the whole design: {@link #upsertIfBetter} has to run
 * in the same transaction as the {@code FOR SHARE} lock on the contest row, and
 * {@link #writeFinalResults} in the same transaction as the {@code FOR UPDATE} that
 * closes the contest. A method that grabbed its own connection would silently break
 * the freeze barrier, so the caller owns the transaction and passes it in.
 */
public final class EntryRepository {

    /**
     * The conditional merge. This one statement is the concurrency control for the
     * entire write path.
     *
     * <p>The {@code WHERE} on {@code DO UPDATE} is what makes it conditional, and
     * being conditional <em>inside</em> the statement is what makes it atomic:
     * Postgres takes a row lock on the conflicting {@code (contest_id, user_id)} row
     * before it evaluates that predicate, so two concurrent submissions for the same
     * player serialise on that row — the second one re-reads the first one's
     * committed value and compares against it. A lost update is therefore not
     * possible, and neither is the read-then-write race that a
     * {@code SELECT}-compare-{@code UPDATE} in application code would open.
     *
     * <p>This is why there is no application-level lock anywhere in this system: no
     * mutex, no per-player stripe, no queue, no coalescer. Contention is per player
     * and is held for the duration of one row update, so submissions from different
     * players never wait on each other at all.
     *
     * <p>A returned row means the merge was applied. No row means the incoming
     * submission was not strictly better and nothing changed — a success, not an
     * error. That is exactly how duplicate delivery and out-of-order retries are
     * absorbed without a dedupe table.
     *
     * <p>The predicate is the same rule as {@code EntryOrdering.isBetter} and
     * {@code RankIndex.put}. Comparing on {@code seq} rather than {@code submitted_at}
     * keeps it immune to clock steps (F11) and to timestamp collisions at 10k/s (F12).
     */
    private static final String UPSERT_IF_BETTER = """
            INSERT INTO contest_entry (contest_id, user_id, score, seq, submitted_at, attempt_time)
            VALUES (?, ?, ?, ?, ?, ?)
            ON CONFLICT (contest_id, user_id) DO UPDATE
               SET score = EXCLUDED.score,
                   seq = EXCLUDED.seq,
                   submitted_at = EXCLUDED.submitted_at,
                   attempt_time = EXCLUDED.attempt_time
             WHERE EXCLUDED.score > contest_entry.score
                OR (EXCLUDED.score = contest_entry.score AND EXCLUDED.seq < contest_entry.seq)
            RETURNING score, seq""";

    /**
     * This {@code ORDER BY} must stay character-for-character equivalent to
     * {@code EntryOrdering.COMPARATOR}, to {@code contest_entry_rank_idx} in
     * V1__init.sql, and to the {@code ROW_NUMBER()} window below. When they
     * disagree nothing fails — the board just ranks people wrongly, and the live
     * order stops matching the final order. Matching the index also keeps this a
     * bounded index scan rather than a sort of the whole contest (F2), which is
     * what lets the top-N read stay inside its budget at 100k entries.
     */
    private static final String TOP_LIVE = """
            SELECT user_id, score
              FROM contest_entry
             WHERE contest_id = ?
             ORDER BY score DESC, seq ASC, user_id ASC
             LIMIT ?""";

    /**
     * The same {@code ORDER BY} as {@link #TOP_LIVE}, verbatim, for the same reason:
     * it must not drift from {@code EntryOrdering.COMPARATOR} or page N of the board
     * stops lining up with page N-1.
     *
     * <p>Cost, plainly: {@code OFFSET} does not skip work. Postgres walks that many
     * index entries and throws them away before it returns the first row, so paging
     * to offset 90,000 in a 100k contest costs roughly 90,000 index entries of work.
     * That is acceptable here — the scan is covered by {@code contest_entry_rank_idx}
     * so it never touches the heap, and 100k is small in absolute terms — but it is
     * linear in depth, not constant. If deep paging ever becomes hot the fix is
     * keyset pagination: carry the last-seen {@code (score, seq, user_id)} tuple and
     * ask for {@code WHERE (score, seq, user_id) < (?, ?, ?)}, which resumes the
     * index scan at the right leaf instead of re-walking to it.
     */
    private static final String PAGE_LIVE = """
            SELECT user_id, score
              FROM contest_entry
             WHERE contest_id = ?
             ORDER BY score DESC, seq ASC, user_id ASC
            OFFSET ? LIMIT ?""";

    private static final String TOP_FINAL = """
            SELECT user_id, score, rank
              FROM contest_result
             WHERE contest_id = ?
             ORDER BY rank ASC
             LIMIT ?""";

    /**
     * Once ranks are materialised, paging is a bounded range scan on
     * {@code contest_result_rank_idx} — the planner seeks straight to rank
     * {@code offset+1} and stops at {@code offset+limit}. So unlike {@link #PAGE_LIVE}
     * the final board costs the same at rank 90,000 as at rank 1, which is the payoff
     * for having written the ranks down at finalisation.
     */
    private static final String PAGE_FINAL = """
            SELECT user_id, score, rank
              FROM contest_result
             WHERE contest_id = ? AND rank > ? AND rank <= ?
             ORDER BY rank ASC""";

    /**
     * A prefix match on the leading columns of the primary key, so it is an index
     * scan over one contest's slice, not a scan of the table.
     */
    private static final String SEARCH_LIVE = """
            SELECT contest_id, user_id, score, seq, submitted_at, attempt_time
              FROM contest_entry
             WHERE contest_id = ? AND user_id LIKE ? ESCAPE '\\'
             ORDER BY user_id ASC
             LIMIT ?""";

    private static final String SEARCH_FINAL = """
            SELECT user_id, score, rank
              FROM contest_result
             WHERE contest_id = ? AND user_id LIKE ? ESCAPE '\\'
             ORDER BY rank ASC
             LIMIT ?""";

    private static final String FIND_ENTRY = """
            SELECT contest_id, user_id, score, seq, submitted_at, attempt_time
              FROM contest_entry
             WHERE contest_id = ? AND user_id = ?""";

    private static final String FIND_FINAL = """
            SELECT user_id, score, rank
              FROM contest_result
             WHERE contest_id = ? AND user_id = ?""";

    private static final String COUNT_FINAL = """
            SELECT count(*)
              FROM contest_result
             WHERE contest_id = ?""";

    private static final String ALL_ENTRIES = """
            SELECT user_id, score, seq
              FROM contest_entry
             WHERE contest_id = ?""";

    /**
     * Final standings go to their own table via one {@code INSERT ... SELECT}.
     * Materialising a {@code final_rank} column on {@code contest_entry} instead
     * would rewrite all 100k rows of the hot table inside a single transaction,
     * holding the exclusive contest lock for the duration and bloating the ranking
     * index (ARCHITECTURE-REVIEW F14). Writing elsewhere leaves the hot table
     * untouched.
     *
     * <p>{@code DO NOTHING} makes the write replayable: startup recovery may re-run
     * a finalisation whose transaction was rolled back by a crash, and a partially
     * visible result set is impossible anyway because the whole thing is one
     * transaction.
     */
    private static final String WRITE_FINAL_RESULTS = """
            INSERT INTO contest_result (contest_id, user_id, rank, score)
            SELECT contest_id, user_id,
                   ROW_NUMBER() OVER (ORDER BY score DESC, seq ASC, user_id ASC), score
              FROM contest_entry WHERE contest_id = ?
            ON CONFLICT (contest_id, user_id) DO NOTHING""";

    /** Rows pulled per network round trip during a rebuild. */
    private static final int REBUILD_FETCH_SIZE = 5_000;

    private final Database db;

    public EntryRepository(Database db) {
        this.db = db;
    }

    /**
     * Merges a submission, keeping whichever of the two attempts is better.
     *
     * @return the placement now stored, or empty when the submission was not an
     *         improvement and nothing was written
     */
    public Optional<RankIndex.Placement> upsertIfBetter(Connection c, SubmissionGate.Stamped s) {
        try (PreparedStatement ps = c.prepareStatement(UPSERT_IF_BETTER)) {
            ps.setString(1, s.contestId());
            ps.setString(2, s.userId());
            ps.setInt(3, s.score());
            ps.setLong(4, s.seq());
            setInstant(ps, 5, s.submittedAt());
            setInstant(ps, 6, s.effectiveAttemptTime());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(new RankIndex.Placement(rs.getInt(1), rs.getLong(2)));
            }
        } catch (SQLException e) {
            throw unavailable("upsert entry " + s.contestId() + "/" + s.userId(), e);
        }
    }

    /** Top {@code limit} while the contest is still open. Rank is the position in this result. */
    public List<RankedEntry> findTopLive(String contestId, int limit) {
        return db.withConnection(c -> {
            try (PreparedStatement ps = c.prepareStatement(TOP_LIVE)) {
                ps.setString(1, contestId);
                ps.setInt(2, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    var out = new ArrayList<RankedEntry>(Math.min(limit, 256));
                    int rank = 0;
                    while (rs.next()) {
                        out.add(new RankedEntry(rs.getString(1), rs.getInt(2), ++rank));
                    }
                    return List.copyOf(out);
                }
            }
        });
    }

    /**
     * Top {@code limit} of a finalised contest. Rank is read, not derived: the
     * standings were frozen at finalisation and must never be recomputed.
     */
    public List<RankedEntry> findTopFinal(String contestId, int limit) {
        return db.withConnection(c -> {
            try (PreparedStatement ps = c.prepareStatement(TOP_FINAL)) {
                ps.setString(1, contestId);
                ps.setInt(2, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    var out = new ArrayList<RankedEntry>(Math.min(limit, 256));
                    while (rs.next()) {
                        out.add(new RankedEntry(rs.getString(1), rs.getInt(2), rs.getInt(3)));
                    }
                    return List.copyOf(out);
                }
            }
        });
    }

    /**
     * One page of a live board. Rank is the position in the full ordering, so it is
     * {@code offset + position + 1} rather than a re-count from 1.
     */
    public List<RankedEntry> findPageLive(String contestId, int offset, int limit) {
        return db.withConnection(c -> {
            try (PreparedStatement ps = c.prepareStatement(PAGE_LIVE)) {
                ps.setString(1, contestId);
                ps.setInt(2, offset);
                ps.setInt(3, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    var out = new ArrayList<RankedEntry>(Math.min(limit, 256));
                    int position = 0;
                    while (rs.next()) {
                        out.add(new RankedEntry(rs.getString(1), rs.getInt(2), offset + ++position));
                    }
                    return List.copyOf(out);
                }
            }
        });
    }

    /** One page of a finalised board. Rank is read, never re-derived. */
    public List<RankedEntry> findPageFinal(String contestId, int offset, int limit) {
        return db.withConnection(c -> {
            try (PreparedStatement ps = c.prepareStatement(PAGE_FINAL)) {
                ps.setString(1, contestId);
                ps.setInt(2, offset);
                // widened: offset + limit is caller-supplied and must not wrap
                ps.setLong(3, (long) offset + limit);
                try (ResultSet rs = ps.executeQuery()) {
                    var out = new ArrayList<RankedEntry>(Math.min(limit, 256));
                    while (rs.next()) {
                        out.add(new RankedEntry(rs.getString(1), rs.getInt(2), rs.getInt(3)));
                    }
                    return List.copyOf(out);
                }
            }
        });
    }

    /**
     * Players in a live contest whose id starts with {@code userIdPrefix}. Returns
     * raw entries, not standings: a live rank is not knowable from a prefix scan and
     * has to come from the in-heap index.
     */
    public List<Entry> searchLive(String contestId, String userIdPrefix, int limit) {
        return db.withConnection(c -> {
            try (PreparedStatement ps = c.prepareStatement(SEARCH_LIVE)) {
                ps.setString(1, contestId);
                ps.setString(2, likePrefix(userIdPrefix));
                ps.setInt(3, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    var out = new ArrayList<Entry>(Math.min(limit, 256));
                    while (rs.next()) {
                        out.add(new Entry(
                                rs.getString(1),
                                rs.getString(2),
                                rs.getInt(3),
                                rs.getLong(4),
                                readInstant(rs, 5),
                                readInstant(rs, 6)));
                    }
                    return List.copyOf(out);
                }
            }
        });
    }

    /** Players in a finalised contest whose id starts with {@code userIdPrefix}. */
    public List<RankedEntry> searchFinal(String contestId, String userIdPrefix, int limit) {
        return db.withConnection(c -> {
            try (PreparedStatement ps = c.prepareStatement(SEARCH_FINAL)) {
                ps.setString(1, contestId);
                ps.setString(2, likePrefix(userIdPrefix));
                ps.setInt(3, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    var out = new ArrayList<RankedEntry>(Math.min(limit, 256));
                    while (rs.next()) {
                        out.add(new RankedEntry(rs.getString(1), rs.getInt(2), rs.getInt(3)));
                    }
                    return List.copyOf(out);
                }
            }
        });
    }

    /**
     * Backslash, {@code %} and {@code _} are all LIKE metacharacters, so a caller's
     * literal text has to be escaped before the trailing {@code %} is appended.
     * Otherwise a {@code %} typed into the search box turns a bounded index prefix
     * lookup into a full scan of the contest — and a bare {@code _} quietly matches
     * players the user did not ask for.
     */
    private static String likePrefix(String literal) {
        return literal.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
    }

    public Optional<Entry> find(String contestId, String userId) {
        return db.withConnection(c -> {
            try (PreparedStatement ps = c.prepareStatement(FIND_ENTRY)) {
                ps.setString(1, contestId);
                ps.setString(2, userId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return Optional.<Entry>empty();
                    }
                    return Optional.of(new Entry(
                            rs.getString(1),
                            rs.getString(2),
                            rs.getInt(3),
                            rs.getLong(4),
                            readInstant(rs, 5),
                            readInstant(rs, 6)));
                }
            }
        });
    }

    /** One player's frozen standing. A primary-key lookup, never a COUNT or a scan (F2). */
    public Optional<RankedEntry> findFinal(String contestId, String userId) {
        return db.withConnection(c -> {
            try (PreparedStatement ps = c.prepareStatement(FIND_FINAL)) {
                ps.setString(1, contestId);
                ps.setString(2, userId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return Optional.<RankedEntry>empty();
                    }
                    return Optional.of(new RankedEntry(rs.getString(1), rs.getInt(2), rs.getInt(3)));
                }
            }
        });
    }

    public int countFinal(String contestId) {
        return db.withConnection(c -> {
            try (PreparedStatement ps = c.prepareStatement(COUNT_FINAL)) {
                ps.setString(1, contestId);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return rs.getInt(1);
                }
            }
        });
    }

    private static final String COUNT_ENTRIES = """
            SELECT count(*)
              FROM contest_entry
             WHERE contest_id = ?""";

    /** How many players have an entry in this contest. */
    public int countEntries(String contestId) {
        return db.withConnection(c -> countEntries(c, contestId));
    }

    /** As {@link #countEntries(String)}, on a caller-owned connection. */
    public int countEntries(Connection c, String contestId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(COUNT_ENTRIES)) {
            ps.setString(1, contestId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    /**
     * Bulk-loads pre-built entries with {@code COPY}, for seeding only.
     *
     * <p>{@code COPY} rather than a batch of inserts because the difference at 100k
     * rows is seconds versus minutes: it skips per-row statement planning and writes
     * far less WAL. That makes it the wrong tool for anything a player triggers — it
     * takes no row locks and does no conditional merge, so it can happily write two
     * rows for one player and violate the primary key. It is safe here only because
     * the caller has already established that the contest has no entries at all.
     *
     * @return the number of rows written
     */
    public long copyIn(Connection connection, List<Entry> batch) throws SQLException {
        if (batch.isEmpty()) {
            return 0L;
        }
        var copy = new CopyManager(connection.unwrap(BaseConnection.class));
        var tsv = new StringBuilder(batch.size() * 96);
        for (Entry e : batch) {
            tsv.append(escape(e.contestId())).append('\t')
                    .append(escape(e.userId())).append('\t')
                    .append(e.score()).append('\t')
                    .append(e.seq()).append('\t')
                    .append(OffsetDateTime.ofInstant(e.submittedAt(), ZoneOffset.UTC)).append('\t')
                    .append(OffsetDateTime.ofInstant(e.attemptTime(), ZoneOffset.UTC)).append('\n');
        }
        try {
            return copy.copyIn(
                    "COPY contest_entry (contest_id, user_id, score, seq, submitted_at, attempt_time)"
                            + " FROM STDIN",
                    new StringReader(tsv.toString()));
        } catch (IOException e) {
            throw new LeaderboardException(RejectionReason.STORE_UNAVAILABLE,
                    "bulk load failed", e);
        }
    }

    /** COPY's text format gives tab, newline and backslash their own meaning. */
    private static String escape(String value) {
        return value.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n");
    }

    /**
     * Rebuilds the in-heap Fenwick index for one contest from the table.
     *
     * <p>This is the startup / first-touch rebuild that makes the index recoverable.
     * The index is <em>derived</em> state — Postgres is the truth — so it is never
     * persisted, never repaired, and never trusted across a restart: it is simply
     * dropped and replayed from here. That is also why the process can be killed at
     * any instant without a consistency story for it.
     *
     * <p>Replaying is idempotent because {@code RankIndex.put} applies only strict
     * improvements, so a partial or repeated load converges on the same state as a
     * clean one.
     *
     * @return the highest {@code seq} present, or 0 for a contest with no entries;
     *         the per-contest sequence resumes from there
     */
    public long loadInto(String contestId, RankIndex index) {
        return db.withConnection(c -> {
            boolean autoCommit = c.getAutoCommit();
            // pgjdbc only opens a server-side cursor — and so only honours
            // setFetchSize — inside an explicit transaction. With autocommit on it
            // buffers the entire ResultSet first, which for a 100k-row contest is
            // precisely the heap spike this method exists to avoid.
            c.setAutoCommit(false);
            try (PreparedStatement ps = c.prepareStatement(
                    ALL_ENTRIES, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)) {
                ps.setFetchSize(REBUILD_FETCH_SIZE);
                ps.setString(1, contestId);
                long maxSeq = 0;
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        long seq = rs.getLong(3);
                        index.put(rs.getString(1), rs.getInt(2), seq);
                        maxSeq = Math.max(maxSeq, seq);
                    }
                }
                c.commit();
                return maxSeq;
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(autoCommit);
            }
        });
    }

    /**
     * Freezes the standings. Runs inside the caller's finalisation transaction, so
     * it is already protected by the exclusive lock on the contest row.
     *
     * @return the number of standings written
     */
    public int writeFinalResults(Connection c, String contestId) {
        try (PreparedStatement ps = c.prepareStatement(WRITE_FINAL_RESULTS)) {
            ps.setString(1, contestId);
            return ps.executeUpdate();
        } catch (SQLException e) {
            throw unavailable("write final results for " + contestId, e);
        }
    }

    // --- JDBC plumbing ------------------------------------------------------

    // timestamptz maps cleanly to OffsetDateTime; going through java.sql.Timestamp
    // would round-trip the value through the JVM default zone for no benefit.
    private static void setInstant(PreparedStatement ps, int index, Instant value)
            throws SQLException {
        ps.setObject(index, OffsetDateTime.ofInstant(value, ZoneOffset.UTC));
    }

    private static Instant readInstant(ResultSet rs, int column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    // The connection-taking methods cannot lean on Database's wrapping, so they
    // translate here and keep STORE_UNAVAILABLE as the single storage-failure code.
    private static LeaderboardException unavailable(String what, SQLException cause) {
        return new LeaderboardException(
                RejectionReason.STORE_UNAVAILABLE, "could not " + what, cause);
    }
}
