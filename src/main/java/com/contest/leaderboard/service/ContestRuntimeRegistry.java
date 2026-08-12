package com.contest.leaderboard.service;

import com.contest.leaderboard.model.ContestRuntime;
import com.contest.leaderboard.model.RankIndex;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Per-contest {@link ContestRuntime} instances, materialised on first touch.
 *
 * <p>Nothing pre-warms this map. A process can be handed traffic for a contest
 * it has never seen — a fresh replica, a restart mid-contest, a contest created
 * on another node — so the first request for a contest is what rebuilds its
 * state from the store.
 */
public final class ContestRuntimeRegistry {

    /**
     * Fills {@code index} from durable storage and returns the highest {@code seq}
     * present for the contest — the value the runtime's counter is seeded from, so
     * newly minted sequence numbers continue past everything already stored.
     */
    public interface Loader {
        long load(String contestId, RankIndex index);
    }

    private final Map<String, ContestRuntime> runtimes = new ConcurrentHashMap<>();
    private final Loader loader;

    public ContestRuntimeRegistry(Loader loader) {
        this.loader = loader;
    }

    /**
     * The runtime for a contest, rebuilding it from the store if this process has
     * not seen the contest yet.
     *
     * <p>{@code computeIfAbsent} is deliberate rather than incidental: it
     * single-flights the rebuild. The rebuild is a full scan of the contest's
     * entries, and a cold contest opening to real traffic gets a hundred concurrent
     * first requests, not one. Under the map's per-key lock exactly one of them
     * runs the scan and the rest block on it, so the store sees a single load
     * instead of a hundred identical ones — and, more importantly, only one
     * {@link RankIndex} and one seed value ever exist, so no two threads can build
     * rival runtimes and hand out overlapping sequence numbers.
     *
     * <p>The mapping function does I/O, which is normally something to avoid under
     * that lock. It is acceptable here because the work is keyed to the contest
     * being loaded and touches no other key in this map, so it cannot deadlock
     * against a concurrent computation for a different contest.
     */
    public ContestRuntime forContest(String contestId) {
        return runtimes.computeIfAbsent(contestId, id -> {
            var index = new RankIndex();
            long maxSeq = loader.load(id, index);
            return new ContestRuntime(index, maxSeq);
        });
    }

    /**
     * Drops one contest's in-heap state. The next request rebuilds it from the
     * store, so eviction costs a rescan but never correctness — Postgres remains
     * the source of truth for both the scores and the high-water sequence number.
     */
    public void evict(String contestId) {
        runtimes.remove(contestId);
    }

    public void evictAll() {
        runtimes.clear();
    }
}
