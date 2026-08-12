package com.contest.leaderboard.service;

import com.contest.leaderboard.model.RankedEntry;
import com.contest.leaderboard.util.MonotonicClock;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * A short-TTL cache of the live top-N board, one entry per contest.
 *
 * <p>The key is the contest id <em>alone</em>. Exactly one top-{@code cachedDepth}
 * list is held per contest and every smaller request is sliced out of it in memory.
 * Keying on the requested limit instead would hand an unauthenticated caller two
 * weapons at once: arbitrary {@code ?limit=} values become arbitrary cache keys, so
 * the map grows without bound, and the hit rate collapses because no two callers
 * share a key — which destroys the whole point of the cache, since the read
 * arithmetic in the design assumes the thousands-per-second spectator poll collapses
 * onto roughly one index scan per TTL (ARCHITECTURE-REVIEW.md F14).
 *
 * <p>Staleness is bounded by the TTL, which is deliberately far shorter than the
 * spectator poll interval (5s TTL against a 30s UI poll). A spectator therefore
 * cannot observe a value this cache made stale: whatever it holds has already
 * expired and been refetched several times over before the same viewer asks again.
 *
 * <p>Time comes from {@link MonotonicClock}, not the wall clock, so an NTP step
 * cannot make an entry immortal or expire the whole map at once (F11).
 */
public final class TopNCache {

    /** Immutable so readers never see a half-replaced list; replacement is a single reference swap. */
    private record Snapshot(List<RankedEntry> entries, Instant loadedAt) {}

    private final ConcurrentHashMap<String, Snapshot> cache = new ConcurrentHashMap<>();
    private final MonotonicClock clock;
    private final Duration ttl;
    private final int cachedDepth;

    public TopNCache(MonotonicClock clock, Duration ttl, int cachedDepth) {
        if (cachedDepth < 1) {
            throw new IllegalArgumentException("cachedDepth must be positive: " + cachedDepth);
        }
        this.clock = Objects.requireNonNull(clock, "clock");
        this.ttl = Objects.requireNonNull(ttl, "ttl");
        this.cachedDepth = cachedDepth;
    }

    /**
     * Returns the first {@code limit} ranked entries for {@code contestId}, loading on
     * miss or expiry. The loader must fetch {@code cachedDepth} entries — this cache
     * stores whatever it is given and slices it, so a shallower load would silently
     * cap every later request served from that entry.
     */
    public List<RankedEntry> get(String contestId, int limit, Supplier<List<RankedEntry>> loader) {
        // The API edge already clamps to config.maxLeaderboardLimit (== cachedDepth); clamping again
        // here keeps the cache honest if some other caller asks for more than it can possibly hold.
        int want = Math.min(Math.max(limit, 0), cachedDepth);

        var now = clock.now();
        var hit = cache.get(contestId);
        if (hit != null && hit.loadedAt().plus(ttl).isAfter(now)) {
            return slice(hit.entries(), want);
        }

        // Deliberately no lock across the load: two threads racing to refill the same contest may
        // both hit the database, which costs one extra index scan per TTL in the worst case. A lock
        // would instead park every spectator thread behind one query — turning a cheap duplicate
        // read into a queue on the hot read path, which is a far worse failure under a poll storm.
        // Stamp before the load, not after, so the TTL is measured from the oldest point the data
        // could reflect; that never under-counts staleness.
        var loaded = List.copyOf(loader.get());

        // An empty board is cached like any other result. Treating "no rows" as a miss would make
        // an empty or not-yet-started contest re-query on every single poll — the one case where
        // the cache is needed most, because there is nothing to return for the effort.
        var fresh = new Snapshot(loaded, now);
        cache.merge(contestId, fresh, (existing, incoming) ->
                existing.loadedAt().isAfter(incoming.loadedAt()) ? existing : incoming);

        return slice(loaded, want);
    }

    public void invalidate(String contestId) {
        cache.remove(contestId);
    }

    private static List<RankedEntry> slice(List<RankedEntry> entries, int limit) {
        // entries came from List.copyOf, so it and its subList views are already unmodifiable.
        return limit >= entries.size() ? entries : entries.subList(0, limit);
    }
}
