# Architecture Review — Live Contest Leaderboard v2

**Reviewer independence:** Mixed, and disclosed. I authored `ARCHITECTURE.md` in this session, so I dispatched an independent reviewer with only the document and the original brief — no design rationale, no conversation history. Most of what follows came from that pass; where I have added my own analysis it is because the independent finding pointed at something larger than it claimed. The bar has been raised accordingly: the job below was to find the reasons my own design is wrong.

**Build stage:** Not started. A P0 here means *do not build this as written* — the fixes are cheap now and expensive in three weeks.

**Basis:** 18 stated requirements (7 from the brief, 11 from the change list of 2026-08-12), 6 inferred (read load, availability target, row size, concurrent-contest count, clock resolution, spectator population). Majority stated — the basis is adequate and the findings below are about correctness, not plausibility.

> ## Verdict: **REJECT**
>
> Three P0s. **The single highest-leverage change:** replace count-on-read ranking with an in-memory Fenwick tree over the bounded score domain. Requirement N8 states that score *is* a bounded integer, and the design was told this and did not use it. Making that one change dissolves F2 entirely, makes the rank cache (F4, F8) unnecessary rather than merely fixable, and removes the only reason the read path was ever a problem.
>
> **Confidence: High** on F1-F3 — these are logic and arithmetic, not judgement. **Medium** on the throughput findings, because nothing in this design has been measured and the review inherits that.

## Summary

The correctness core the document is proudest of is genuinely sound: `ON CONFLICT DO UPDATE ... WHERE (new tuple) < (existing tuple)` makes the best-score merge atomic on a Postgres row lock, with no application-level locking anywhere. That holds. Three things around it do not.

First, each of the design's three headline guarantees has a hole. *"Never lose an in-time submission"* is defeated by its own retry path — a 503 restamps `submittedAt`, so the retry either loses a tie the player had already won or falls outside the 5-second grace and is rejected permanently, with no history to recover from. *"Never report an ordering the rule does not produce"* is violated by the rank cache, which can tell two different players they are both rank 7. *"Never accept a score into a finalised contest"* is enforced only by an in-process phase cache with a 1-second TTL, with no database-level guard at all.

Second, the load arithmetic that justifies the entire shape is wrong in both directions simultaneously. The write ceiling that forces the coalescer into existence is unsourced and roughly 5x pessimistic — Postgres has native group commit, so 10,000 commits/s is not 10,000 fsyncs/s. Meanwhile the read cost the document waves through as "roughly 3 dedicated cores" is understated by 30-50x, and the component the design added to fix it does not fix it.

Third, and most annoying because it was avoidable: the design has a requirement telling it that score is a bounded integer and never uses it. That single fact makes exact live rank an O(log S) array operation instead of a 100,000-row database count, and everything the read path struggles with disappears.

## Complexity tribunal

| Pattern | Verdict | Evidence |
|---|---|---|
| Microservices / >3 deployables | **Not present — acquitted** | One deployable. Zero split triggers fired and the document says so explicitly. This is right. |
| Event-driven / message bus | **Not present — acquitted** | No broker. The document considered one and rejected it on force ("the drain rate is unchanged"), which is the correct reasoning. |
| Distributed / sharded / NoSQL store | **Not present — acquitted** | Single Postgres primary at ~7 MB/contest and a workload far under the single-node anchor. Correct by a wide margin. |
| **Cache** | **CONVICTED** | Acquittal needs four things. Stated p99 target: ✅ 1 s. Modelled uncached latency that *misses* it: ❌ — the document's own budget says an uncached rank read is 27 ms against 1,000 ms. **The cache is not needed for latency and the design never claims otherwise.** Estimated hit rate: ❌ — ">90%" is asserted as a precondition, never derived, and F6 shows a whole class of users who never hit. Stated staleness tolerance: ❌ — 5 minutes came from the requirement, and nobody checked it against what a player will accept. See F4. |
| **Custom batching (SubmissionCoalescer)** | **CONVICTED** | Its sole justification is one unsourced number that reimplements a feature Postgres ships. See F5. |

Two acquittals on the patterns that usually sink a design, and two convictions on the two components the design added itself. That is a recognisable shape: the deployment topology was disciplined and the optimisations were not.

---

# Findings

## F1 — [P0] A retry restamps `submittedAt`, so an in-time submission loses its tie or is lost outright

**Location:** write-path sequence, the `503` branch — *"safe to retry — the merge is idempotent, but `submittedAt` will be restamped later"*; SubmissionCoalescer failure table, load-shed row; must-not-get-wrong #1.

**Failure scenario.** Contest `endsAt = 12:00:00`, grace to `12:00:05`. Players u1 and u2 both hold score 990.

1. u1's request arrives `11:59:58.000`. Its batch hits the 2 s statement timeout → 503 returned at `12:00:00.1`.
2. u2's request arrives `11:59:58.500`, commits normally, `submitted_at = 11:59:58.500`.
3. u1 honours `Retry-After` and retries at `12:00:03`. It is **restamped** `submitted_at = 12:00:03`.
4. The conditional upsert compares equal scores and a later stamp — u1 is now ranked **below** u2, having physically submitted 500 ms earlier.

With a `Retry-After` of 5 s, or a client that backs off at all, the retry is stamped `12:00:06` — past `endsAt + 5 s` → **409 CONTEST_CLOSED, terminal, and the attempt is gone forever**, because D7 keeps no history to recover from.

**The same root cause has a second mouth.** The document claims the stamp is taken "before validation, so queueing never eats the grace". It eliminates queueing *inside the gate*, which is microseconds, and does nothing about the queueing that actually matters — the TCP accept backlog and the HTTP server's request queue, both *upstream* of the stamp and both at their deepest in the final seconds before `endsAt`, when every player rushes the deadline. A request whose bytes hit the socket at `endsAt − 0.1 s` and sits 6 s in the accept backlog is stamped `endsAt + 5.9 s` and rejected.

**Why it matters.** This is a direct violation of must-not-get-wrong #1 and of requirement N5, on the system's own failure path, at the exact moment when load — and therefore 503 probability — is highest. The document's claim that "the conditional upsert makes the retry a no-op" is true for *score* and false for *rank*, and it never distinguishes the two.

**Recommended fix.** The stamp must be assigned once per **logical submission**, not once per delivery:

- Return the stamp on the 503 (`X-Submission-Stamp`) and accept it back on retry, validated as `≤ now` and `≥ now − grace`; **or** have the client send a `submissionId` UUID and keep a short-lived stamp table keyed on it.
- Take the stamp from the connection/request arrival timestamp the HTTP server already exposes, via a filter at the accept path — not from the handler.
- Instrument accept-queue delay as a first-class SLI and size `graceWindow` from its measured p99 instead of picking 5 s. This is what open question O2 was actually asking and it is not answerable without that measurement.
- Make `Retry-After` sub-second and randomised, and cap total retry latency inside the grace window.

**Basis:** Known fact — this follows from the document's own text.

---

## F2 — [P0] The read path is 30-50x over its stated budget; the box saturates at the stated load

**Location:** Complexity justification, rank-cache row ("3,300 count queries/s instead of ~333 — roughly 10x"); getMyRank sequence note ("8 ms typical, 20 ms worst"); risk R1 ("roughly 3 dedicated cores").

Three independent errors, each of which alone would be a finding, and they compound.

**Error A — the 10x cache saving is the mean of a bimodal distribution, and the peak is unchanged.** Risk R3 already notices that TTLs expire together and then never carries it back into the arithmetic. At contest start all 100,000 players miss within the same 30 s window; a uniform 5-minute TTL means they expire together, forever. Steady state is not 333/s — it is **3,333/s for ~30 s every 5 minutes, and ≈0/s in between**. The peak the box must survive is exactly the uncached peak. The rank cache's entire justification is computed on an average that never occurs.

**Error B — the count cost is proportional to rank, and the median player is nearly the worst case.** The query range-scans exactly `rank − 1` index entries. The document itself says a player's rank "is usually far outside the visible top of the board" — so the median `getMyRank` scans ~50,000 entries and the p95 scans ~95,000. "8 ms typical, 20 ms worst" inverts the distribution: typical *is* near worst.

**Error C — it will not be an index-only scan.** Index-only scans need the visibility map's all-visible bit. `score`, `neg_score` and `submitted_at` are all indexed, so **every successful merge is a non-HOT update**: it dirties a heap page, clears that page's all-visible bit, and appends a new index tuple. Under a continuous improvement stream against a ~1,000-page table, essentially every page loses all-visible within a second and autovacuum never catches up. The scan degrades to an index scan with a heap fetch per tuple — 3-5x slower while the table is still in `shared_buffers`, worse once bloat pushes it out. The document mentions vacuum, bloat, `fillfactor` and HOT exactly zero times.

**Compounded:** peak 3,333/s × ~40 ms ≈ **133 core-seconds per second**, not 3 cores — on the same box already parsing 10,000 HTTP submits/s. Separately, 3,333/s × 20 ms = **67 concurrent JDBC connections at peak**, against a pool the document sizes at "~2 connections per contest". Pool exhaustion arrives before CPU saturation and converts directly into 503s or multi-second queueing, breaching the 1 s SLA on the read path.

**Why it matters.** R1 is flagged as a risk but with the wrong magnitude, so it reads as "may need tuning" when it actually means "the design does not work at the stated load". The skill's own rule applies: arithmetic showing the design is *already* over a limit is a P0, not a risk.

**Recommended fix.** Stop counting on read — see *The simpler alternative* below, which removes this finding entirely rather than mitigating it. If count-on-read is kept regardless: jitter the TTL (5 min ± 40%), add single-flight per cache key so N concurrent misses produce one query, set `fillfactor = 70` with aggressive per-table autovacuum, move `final_rank` off the hot row, and size the pool from peak read concurrency rather than from the write path.

**Basis:** Known fact (Errors B and C are mechanical); Assumption on the 3,333/s input, which inherits A1.

---

## F3 — [P0] Finalisation is unenforced in the database, mis-timed by ~2 s, unowned, and unrecoverable

**Location:** Contest lifecycle state machine and the `FINALISING` note; the finalisation SQL; Data table ("phase cached in-process, 1 s TTL").

Four holes, one component.

1. **The barrier arithmetic is wrong.** `endsAt + grace(5 s) + window(100 ms)` reaches only the moment the last window *closes*. That batch then has to commit, under a 2 s statement timeout and a documented retry path. The correct barrier is `endsAt + grace + window + statementTimeout` ≥ **`endsAt + 7.1 s`** — and unbounded if the batch 503s and clients retry inside the grace. Starting at 5.1 s means the last batch commits *after* `UPDATE contest SET phase='FINAL'`, which is precisely the race `FINALISING` was invented to close. Those players get `final_rank IS NULL` in a published result.

2. **Nothing in Postgres enforces the freeze.** The upsert has no join to `contest.phase`, no trigger, no constraint. The only guard is `SubmissionGate` reading a phase cached with a **1-second TTL**. A post-final write is admitted by an in-process cache. Worse, the finalisation transaction takes no lock the writer also takes: under READ COMMITTED a batch committing between the `ROW_NUMBER()` snapshot and the `COMMIT` is invisible to the ranking — and in the reverse order, the 100k-row `UPDATE` deadlocks against an in-flight batch, killing 1,000 players' submissions at the most sensitive second of the contest.

3. **No component owns the clock-driven transitions.** "Server clock reaches `startsAt`", "passes `endsAt`", "wait for the flusher to drain" — there is no scheduler, timer or job runner in the container diagram or the component list. This is a real omission in my own diagram, not a documentation nitpick: if phase is instead computed lazily on read, a contest with no traffic after `endsAt` **never finalises** and `final_rank` is never materialised.

4. **`FINALISING` has no restart recovery.** If the JVM dies mid-finalisation, `phase` is not yet FINAL, `final_rank` is NULL, and nothing on startup resumes it. `FINAL` is documented as irreversible; nothing makes `FINALISING` recoverable.

**Recommended fix.** Make the database the enforcement point: add `FROM contest c WHERE c.contest_id = $1 AND c.phase IN ('RUNNING','GRACE')` to the upsert, or a BEFORE trigger. Take `SELECT ... FROM contest WHERE contest_id = $1 FOR UPDATE` at the head of both the batch transaction and the finalisation transaction so they strictly serialise in one direction. Persist `FINALISING` and have startup scan for contests in `FINALISING`, or past the barrier with `phase != 'FINAL'`, and finish them. Add a named `ContestLifecycleScheduler` to the container diagram. Correct the barrier to include the statement timeout.

**Basis:** Known fact.

---

## F4 — [P1] The rank cache violates the design's own uniqueness guarantee and its error is unbounded

**Location:** Data table ("Staleness bound: up to 5 minutes"); the ordering rule ("ranks are dense and unique with no shared positions"); requirement coverage N4.

**Three distinct problems, none covered by the N4 note.**

**The post-commit refresh is either impossibly expensive or actively wrong.** At 10,000 submits/s each player submits roughly every 10 s. If the refresh recomputes rank, that is **10,000 count queries/s** — 30x the uncached read load and absent from every budget in the document. If instead it refreshes only `score`, the cache now holds a rank computed for a *different* score: a player who just improved 500 → 990 is shown `score: 990, rank: 41,201`, where 41,201 was their rank at 500, for up to five minutes. That is the most visible number in the product, wrong in the most confusing possible direction — score up, rank unchanged. **The document never says which of the two it does.**

**"Up to 5 minutes" is a time bound presented as an accuracy bound.** At 10,000 submits/s, five minutes is **3,000,000 submissions**. A cached rank of 50,000 can be tens of thousands of positions wrong when it expires, and the player watches their rank jump from 100 to 5,000 with no score change — indistinguishable from a rigged board, which is must-not-get-wrong #2 stated in the document's own words.

**Two players can simultaneously be told they are rank 7.** u1's cached rank 7 from four minutes ago coexists with u2's freshly computed rank 7. The system reports an ordering the rule does not produce — a hard invariant violation, not a perception problem. The same holds across endpoints: a cached `getMyRank` of 3 while the 5-second-fresh `getLeaderboard` top-10 does not contain that player. The document lists this under "things a newcomer gets wrong"; it is a design defect, not a reader misunderstanding. Note also that read-your-own-writes on `getMyRank` was used to *veto CQRS* in the pattern selection, and this design does not deliver it either.

**Recommended fix.** Preferred: delete the rank cache, per *The simpler alternative*. If it stays: serve a **percentile band** ("top 12%") while live and an exact rank only at FINAL — a band is stable under drift and is what a rank-50,000 player actually wants. Otherwise bound the error by invalidating on a global submission counter rather than wall-clock TTL, and put `computedAt` in the UI. Close O3 before shipping, not after.

---

## F5 — [P1] The coalescer's justification is unsourced, its own numbers contradict each other, and its validation metric will read ≈1.00

**Location:** Pattern selection ("10k individual commits means 10k WAL fsyncs/s, roughly 5-10x what a single node sustains"); SubmissionCoalescer scaling model ("15-20 batches/s"); write-path budget ("30 ms" for 1,000 rows); observability (`window_collapse_ratio`).

**"One commit = one fsync" is false.** Postgres already has group commit: with N concurrent committers a single WAL fsync flushes all of their commit records, and `commit_delay`/`commit_siblings` exist to widen that window deliberately. **The coalescer is a userspace reimplementation of a feature the database ships**, with strictly worse semantics — restamping on retry (F1), all-1,000-or-nothing batch failure, and a single-threaded serial writer. The asserted ceiling of ~1,000-2,000 commits/s is well below commonly measured single-node figures on NVMe for a keyed-update workload. Since binding constraint A is the *sole* justification for the riskiest component in the design, and that component is the direct cause of F1, the whole thing rests on one number the document itself admits was never measured.

**The internal numbers contradict each other.** A 1,000-row upsert at 30 ms means 33 batches/s serially; the scaling model says the ceiling is 15-20 batches/s. Both cannot be true. At the configured `maxBatchRows = 5,000`, linear scaling gives ~150 ms per batch, which **exceeds the 100 ms window** — the flusher falls permanently behind, the buffer grows, and the design walks straight into the shed-and-retry loop of F1 and F10.

**The validation metric measures the wrong thing.** `window_collapse_ratio` is named as "the one number that says whether coalescing is earning its complexity". With 1,000 submissions per window spread over 100,000 players, expected distinct users ≈ 995 — **the ratio will read ≈1.005**. The real benefit is fsync and transaction amortisation, not row collapse. The document's neatest line — "the performance mechanism and the domain rule turn out to be the same operation" — is rhetorically satisfying and empirically near-zero at this participant count. The duplicate-key constraint it rests on is real but rarely fires, so the collapse remains a *correctness* requirement and is not a throughput win.

**Recommended fix.** Make the build order's stage-1 measurement a **hard gate**, not advisory: run per-request upserts at load with `synchronous_commit = on`, then with `commit_delay = 100` / `commit_siblings = 10`, before building stage 4 at all. Replace `window_collapse_ratio` with `transactions_per_second` and `fsync_wait_p99`; keep collapse ratio only as a per-player duplicate-rate diagnostic. Recompute `maxBatchRows` from a measured per-row cost so batch time stays inside the window.

---

## F6 — [P1] `getMyRank` "not found" is required by the brief and does not exist anywhere in the design

**Location:** getMyRank sequence — every branch returns 200; the rank count query; the requirement coverage table. The brief states: `getMyRank(contestId, userId) → { rank, score } | not found`.

**Failure scenario.** u42 opens the page and never submits. The count query is written as a single statement comparing against "u42's tuple" — **u42 has no tuple**. The query is not merely wrong, it is undefined; a real implementation needs two steps (fetch my row, then count) and the document shows one. There is no 404 branch, no negative cache entry, and no handling in the FINAL branch either, where the primary-key lookup returns no row.

**Compounding:** a never-submitted player polling every 30 s is a permanent 100% cache miss. In a contest where a meaningful share of 100,000 "participants" are lurkers, this alone can push `rank_cache_hit_ratio` below the 90% floor the document says the read arithmetic depends on.

Also unhandled: an **empty contest** (does the top-N cache store `[]`, or treat empty as a miss and re-query on all 3,300 rps?); **a single participant**; and **score 0 versus no submission** — a 0-scorer outranks a non-submitter, so live rank is over *submitters*, not participants. A player told "rank 3" one minute in will read it as rank 3 of 100,000.

**Recommended fix.** Add the 404 branch to the diagram. Specify the two-statement form, or a single `LEFT JOIN LATERAL`. Cache negatives with a short TTL (10-30 s) and a tombstone marker. Return `outOf` alongside `rank` and state explicitly that the denominator is submitters. Make the top-N cache store empty results.

---

## F7 — [P1] The `attemptTime + 2 s` skew rule permanently rejects every submission from an honest player with a fast clock

**Location:** The two timestamps, clock hazards — "Rejected if `attemptTime > submittedAt + 2 s`"; write-path `400 INVALID_SUBMISSION`, marked terminal.

**Failure scenario.** A phone's clock runs 4 seconds fast — extremely common, and not a cheat. Every attempt that player makes for the whole contest produces `attemptTime > submittedAt + 2 s` → **400, terminal, do not retry**. Every submission discarded, permanently, with no recovery path and no history to reconstruct from. Must-not-get-wrong #1 violated for an entire class of honest users, implemented as an input-validation rule.

**Recommended fix.** Clamp instead of reject: `effectiveAttemptTime = min(attemptTime, submittedAt)`. A fast clock then cannot buy eligibility, because the clamped value can never exceed server receipt time. A backdated clock still buys nothing, because `attemptTime` never touches ordering. Zero false rejections. Keep a counter on how often the clamp fires as the anti-cheat signal the rejection was reaching for.

---

## F8 — [P1] `ConcurrentHashMap` has no TTL and no bound — the cache as specified is a memory leak

**Location:** Container diagram and table ("`ConcurrentHashMap`, heap — cached rank 5 min TTL, cached top-N 5 s TTL"); assumption A2.

`ConcurrentHashMap` has no expiry mechanism. A TTL implemented as a `computedAt` field checked on read means stale entries are *ignored* but never *removed*. After three back-to-back 100k-participant contests the map holds 300,000 entries, 200,000 of them for finished contests nobody will ever read again. There is no `maximumSize`, no LRU, no sweeper thread and no per-contest eviction path — the lifecycle note says "rank caches are dropped" and names neither a mechanism nor an owner. Over a day of contests this is heap exhaustion, presenting as a full-GC death spiral on the box that is simultaneously serving 10,000 writes/s.

**Recommended fix.** Name Caffeine (or equivalent) with `expireAfterWrite(5, MINUTES)`, a `maximumSize` derived from A2, and `recordStats()` to actually produce the hit-ratio metric the document already depends on. Add explicit `invalidateAll(contestId)` on the FINAL transition, driven by the lifecycle component from F3.

---

## F9 — [P1] Timeouts exceed the SLA they sit inside, and the stated p95 is not a p95

**Location:** SubmissionCoalescer ("2 s statement timeout"); RankService ("timeout 1 s"); write-path budget total; coverage N10.

A checkpoint stall makes the batch statement run the full 2.0 s before timing out, then the 503 is written. The submit request returns at ~2.1 s against a 1 s SLA — **breached by design on the failure path**, and breached for all ~1,000 requests in that batch at once. RankService's 1 s timeout plus HTTP and serialisation also exceeds 1 s on its slow path.

Separately, the budget sums five per-hop p95 values and labels the sum "p95". Summing per-hop p95s is not a valid p95 of the total, and here the hops are positively correlated (same load, same flusher thread), so the true tail is worse rather than better. More importantly, because 1,000 requests share one batch's fate, **latency is common-mode**: one slow flush breaches the SLA for 1,000 users simultaneously instead of for 5% of users independently. p95 is the wrong statistic for a batched system.

**Recommended fix.** Set `statement_timeout` to ~700 ms — below the SLA minus the already-consumed budget — not 2,000 ms. Make the client-visible deadline explicit and smaller than the SLA. State the budget as p99 with a modelled tail rather than a sum of p95s, and add a batch-latency histogram as a first-class SLI, since the batch, not the request, is what actually fails.

---

## F10 — [P1] Little's Law gives 1,320 blocked threads, and the only backpressure is a positive feedback loop

**Location:** SubmissionCoalescer concurrency model ("request threads block on a future completed by the flusher"); container table ("threads in one JVM"); failure table (shed at buffer > 5,000); write-path 503.

Acknowledge-after-commit holds each submit request ~132 ms. At 10,000 req/s that is **1,320 concurrently blocked request threads** minimum, before any read traffic. On platform threads that is ~1.3 GB of reserved stack and a context-switch load the document never budgets. Java 21 is specified, so virtual threads solve this — but they are never mentioned, and "threads in one JVM" reads as platform threads. This has to be stated explicitly, because with platform threads the design does not start.

Second: the only backpressure is `503 + Retry-After` to an **unauthenticated, untrusted client** with no guarantee it honours the header. A shed event produces 5,000 simultaneous retries, which raises the arrival rate, which sheds more — a positive feedback loop with no damping, and every cycle restamps `submittedAt` (F1). There is no retry budget, no jitter requirement, no circuit breaker and no admission control beyond a buffer-depth cliff.

**Recommended fix.** State virtual threads (or an async handler with a completion callback) explicitly in the component contract. Randomise `Retry-After` in a sub-second range. Add a token-bucket admission limiter in front of the gate so shedding is smooth rather than cliff-edged. Publish a documented client retry policy with capped attempts and full jitter, since the client is the only thing standing between a shed and a lost attempt.

---

## F11 — [P1] Every ordering and lifecycle guarantee rests on an unqualified server wall clock

**Location:** The two timestamps — both listed hazards are *client* clock; state machine transitions on "server clock reaches/passes".

NTP steps the server clock back 200 ms at `11:59:59.9`:

- Two equal-score submissions received 100 ms apart get stamps in **inverted order**; the later attempt permanently outranks the earlier.
- The phase machine has already moved `RUNNING → GRACE`; the clock steps back before `endsAt`, and `GRACE → RUNNING` is not a legal transition. Behaviour is undefined.
- A step *forward* past `endsAt + 5 s` instantly closes the grace and rejects in-flight in-time attempts.

The document enumerates client clock hazards carefully and then builds ranking, the accept cutoff and every phase transition on an unqualified system clock.

**Recommended fix.** Stamp from `System.nanoTime()` offset once against wall clock at contest start — monotonic and immune to steps — enforced strictly increasing per contest via an `AtomicLong`. Derive `endsAt`, grace and the finalisation barrier as monotonic offsets from the same anchor. Alarm on wall-clock/monotonic divergence beyond the skew tolerance. Add a third row to the clock-hazard table for the server.

---

## F12 — [P2] Server-stamped ordering changes the brief's semantics, and at 10k/s the stamp's resolution collapses the tie-break onto `userId`

**Location:** The two timestamps; D2; coverage R3, marked with no gap. The brief's API is `submitScore(contestId, userId, score, submittedAt)` — caller-supplied, and it is the tie-break key.

Server-stamping was chosen deliberately and is defensible — this finding is not relitigating it. Two consequences are undocumented.

**The coverage table overstates R3.** Under the brief's rule, tie-breaking on a client-supplied `submittedAt` is exactly what makes out-of-order and duplicate delivery *not* affect the result. Server-stamping makes ordering a function of network jitter, retries and thread scheduling — then the table marks R3 ("out-of-order and duplicated delivery") as fully satisfied. It is satisfied for score, not for the tie-break. Mark it **Partial**.

**This matters more than it looks** because score is a bounded integer and contest scores are usually coarse. If ~100 distinct scores are achievable across 100,000 participants, ~1,000 players share each score and **the tie-break decides almost every rank on the board**, not a rare edge.

**Clock resolution is unstated.** `System.currentTimeMillis()` gives milliseconds, so at 10,000/s **every 10 submissions in the same millisecond tie**, and ordering collapses to `userId` — `u1` systematically beats `u99999` at equal score for the entire contest. Even at true microsecond resolution, ~50 exact collisions per second remain. The total-order claim is true; the fairness claim is not, and is unstated.

**Recommended fix.** Record in D2 that ordering is arrival-ordered rather than attempt-ordered, and that this supersedes the brief. Mark R3 Partial. Specify the stamp as a per-contest strictly-monotonic `AtomicLong` (folds into F11's fix) so receipt order is preserved exactly and equal stamps never occur.

---

## F13 — [P2] `neg_score` is unnecessary, and the justification given for it is factually wrong

**Location:** The ordering rule ("the first key sorts descending and the second ascending, which blocks a direct row-value comparison"); complexity justification ("degrades to a filter over the whole contest").

Postgres supports per-column index direction: `CREATE INDEX ... ON contest_entry (contest_id, score DESC, submitted_at, user_id)` produces exactly the required order at identical scan cost. What mixed direction blocks is only the *row-value comparison syntax* `(a,b,c) < (x,y,z)` — a convenience. The longhand predicate uses the DESC index perfectly well. So the claim that deleting `neg_score` "degrades to a filter over the whole contest" is false; the honest cost is three lines of SQL instead of one.

What `neg_score STORED` actually costs: 4 bytes per row, extra WAL per update, a **fifth** place the ordering must be kept in sync (the document already says four places must agree — it is five), and an untested dependency on how `EXCLUDED` exposes a `GENERATED ALWAYS ... STORED` column inside `ON CONFLICT`. That last point matters, because **the document never writes the actual upsert SQL** — the single most load-bearing statement in the design is the one piece of SQL not shown.

**Recommended fix.** Either drop `neg_score` for a `score DESC` index, or keep it and write the predicate as `(-EXCLUDED.score, EXCLUDED.submitted_at) < (contest_entry.neg_score, contest_entry.submitted_at)` so nothing depends on generated-column semantics in `ON CONFLICT`. Correct the complexity-justification row. Put the real upsert SQL in the document.

---

## F14 — [P2] Three unbounded inputs: `limit`, concurrent contests, and the finalisation write

**Grouped because each is the same mistake — a number the design never bounds.**

**`limit` is unvalidated.** `getLeaderboard(contestId, limit)` takes a caller-supplied limit and only `score` is validated at the gate. An unauthenticated caller sends `?limit=100000` and gets a 100k-row index scan plus heap fetches on a box already at capacity, trivially repeatable. Separately, if the top-N cache is keyed on `contestId` alone, a `limit=50` request served from a `limit=10` entry returns 10 rows; if keyed on `limit`, then 3,300 rps across arbitrary limits gives a low hit rate and unbounded entries — and the claimed "3,300 index scans/s instead of 0.2/s" saving evaporates. *Fix:* clamp to a documented maximum (100), cache one top-100 per contest and slice in memory.

**Concurrent contests are never bounded.** The 10k/s peak is presumably system-wide, but the flusher thread, connection pool, heap, cache herd and TTL model are all sized *per contest* with no K. At K = 20: twenty flusher threads all writing the same primary (so the "one serial writer, no contention" property is gone), 40+ write connections, 300 MB of cache, twenty independent cold-start herds. `contest_entry_rank_idx` spans all contests and grows monotonically with no retention or archival anywhere. *Fix:* add concurrent-contest count to the forcing table, re-derive pool/heap/thread numbers as functions of K, partition `contest_entry` by `contest_id` and detach on FINAL + N days.

**Finalisation's "under 500 ms" is unsupported.** One transaction sorting 100k rows and then updating all 100k of them rewrites the entire table. With default `fillfactor = 100` on an already-bloated table (F2 Error C), most updates will not be HOT — 100k new heap tuples plus 100k new index entries plus WAL for all of it, in one transaction holding row locks throughout. Seconds, not 500 ms. This also contradicts the pattern-selection argument, which fired zero split triggers partly on "nothing runs longer than ~30 ms". *Fix:* write `INSERT ... SELECT` into a separate `contest_result(contest_id, user_id, rank)` table — no dead tuples, no locks on the hot table, buildable during `FINALISING` — and serve the FINAL read path from it.

---

## P3 — smaller items

- **`202 Accepted`** is semantically wrong for a response issued *after* durable commit, and actively invites the misreading the document warns against ("acknowledging before commit"). Use 200. The brief specifies `submitScore → void`.
- **"Exclusive writer? Yes — the only writer in the system"** contradicts the same row's Readers column, which lists the finalisation job writing `final_rank`. There are two writers; the invariant is "one writer of the *ranking* columns".
- **~64 B/row** ignores the 24-byte heap tuple header, alignment and `text` keys. With UUID-shaped ids as `text` the row is ~140 B and the index is comparable: 7 MB → 30 MB+ before bloat. A2 is labelled an assumption, but this one is checkable arithmetic.
- **The read-load derivation** uses one parenthetical (100k ÷ 30 s) to justify two different numbers. Spectators are a separate population and are never estimated, so peak read load is genuinely unbounded rather than merely assumed.
- **Peak write load is labelled "Known fact"** in the forcing table, while R2 and Confidence both say it was stated, not measured. It is an Assumption, and every derived number depends on it.
- **The 30 ms upsert figure** assumes a 100% `shared_buffers` hit rate on 1,000 random PK probes and ignores full-page images, which after a checkpoint can multiply WAL volume ~5x for each page's first touch. Checkpoint interaction is discussed nowhere.

---

# The simpler alternative

Mandatory under the review method, and here it is not a concession — it is faster, exact, and smaller than what it replaces.

**Requirement N8 says score is a bounded integer. Use it.**

| Component | Design |
|---|---|
| Deployable | One JVM, Java 21, **virtual threads** (F10) |
| Durable store | Postgres, `contest_entry`, one row per player. **Conditional upsert per request** — no coalescer. Rely on Postgres's native group commit; tune `commit_delay`/`commit_siblings` if measurement demands it (F5) |
| Rank index | **Per-contest Fenwick tree over the bounded score domain**, held in heap. `int[1_048_576]` ≈ 4 MB, or 65,536 coarse buckets ≈ 256 KB plus an exact count within the player's own bucket |
| `getMyRank` | `tree.countStrictlyAbove(score)` + same-score players with an earlier `submittedAt`. **O(log S) ≈ 20 array operations — microseconds, exact, live** |
| `getLeaderboard` | Index scan `LIMIT N` with a 5 s cache, unchanged |
| Rank cache | **Deleted.** There is nothing to cache — the tree *is* the index, and it is exact |
| Restart | Rebuild the tree with one `SELECT score, count(*) ... GROUP BY score` — a single scan, seconds |

**What this dissolves rather than mitigates:** F2 entirely (no count-on-read, so no 133 core-seconds, no herd, no index-only-scan dependency, no vacuum sensitivity). F4 entirely (no staleness, no duplicate ranks, no score/rank mismatch, read-your-own-writes restored). F8 entirely (no TTL'd cache to leak). F5's risk (the coalescer becomes a measured optimisation rather than a load-bearing assumption). It still satisfies N1 (Postgres primary) and still uses a local in-heap structure per N3 — it simply spends that memory on an *exact live index* instead of an *approximate stale copy*.

**Cost:** ~4 MB per contest against the ~15 MB the rank cache was already budgeted. It is strictly cheaper.

**The proposed design beats this only if:** score stops being a bounded integer, **or** ranks must be exact across multiple application nodes without a shared index. Requirement N8 explicitly establishes the first as false, and D5 explicitly scopes the system to one node — so neither condition holds today. That makes the count-on-read + TTL-cache design **speculative complexity in service of a constraint that does not exist.**

---

# Load-bearing assumptions

| Assumption | If wrong, what changes | Validation action |
|---|---|---|
| 10,000 submits/s peak | Every derived number: window size, batch size, thread count, pool size, and whether the coalescer should exist at all | Ask where the number came from. Then load-test stage 1 without the coalescer and find the real per-request ceiling |
| Single-node Postgres cannot sustain ~10k commits/s | The coalescer's entire justification, and therefore F1's root cause | `pgbench` a keyed-update workload at `synchronous_commit=on`, then with `commit_delay=100` — a two-hour experiment that may delete a component |
| Every participant polls both endpoints every 30 s | Both cache TTLs, the pool sizing, and F2's magnitude | Instrument the real poll pattern in stage 1. Spectators are a separate, unestimated population |
| Score domain is coarse (~100 distinct values) | Whether the tie-break decides most ranks (F12) or almost none | Ask the game designer. This is a one-question answer that changes how much F12 matters |
| One concurrent contest | Flusher threads, pool, heap, index growth (F14) | State K explicitly in the forcing table |

# First bottleneck

**The rank-count read path**, saturating at roughly **0.06x** of the stated load — i.e. it is already over by ~16x on an 8-core box. Peak 3,333 `getMyRank`/s × ~40 ms ≈ 133 core-seconds/s of database CPU, before the 10,000 writes/s share the same machine. The JDBC pool exhausts even earlier, at ~67 concurrent read connections against a pool sized for ~2.

Note this is *not* the component the design was optimised around. Every piece of added machinery — the coalescer, the batching, the window — addresses the write path, which the arithmetic in F5 suggests was never the binding constraint. **The design hardened the side that was fine and left the saturating side to a cache that does not reduce its peak.**

# Open questions blocking a firmer verdict

1. **Where does 10,000 submits/s come from?** If it is aspirational rather than measured, F5's conviction becomes a deletion and the coalescer — with F1 attached to it — leaves the design entirely.
2. **How many distinct scores are achievable?** This decides whether F12 is an edge case or the thing that decides most of the board.
3. **How many concurrent contests?** Every per-contest number in the document is unmultiplied.

# What I tried to break and could not

Stated for honesty, because a review that only lists failures is not calibrated:

- **The conditional upsert as a concurrency primitive holds.** `ON CONFLICT DO UPDATE ... WHERE (new) < (existing)` takes a row lock per player and cannot lose an update, across batches or across connections. I tried to construct an interleaving that loses a better score and could not. Removing application-level locking entirely was the right call.
- **The duplicate-conflict-key observation is correct.** Postgres genuinely rejects a statement that touches the same conflict key twice, so batching genuinely requires the merge. The claim is true; it is only its *throughput* significance that F5 disputes.
- **Acknowledge-after-commit is the right default** and the document is right that changing it would silently break its main promise. F1 attacks the stamp's stability, not this rule.
- **The deployment topology is correct and well argued.** Zero split triggers, one deployable, no broker, no sharding — three of the four tribunal patterns acquitted cleanly. This is the part of the design that would survive a much harsher review than this one.
- **JVM restart mid-contest loses nothing acknowledged.** Because nothing is acknowledged before commit, a crash costs only the open window's unacknowledged requests, which clients retry. The cache is cold afterwards, which is F2's herd, not a correctness loss.

---

**Re-run this review after revision.** A review that is never re-run has no enforcement, and the fixes above interact: F1's stamp change touches F11's clock, and the simpler alternative removes three findings outright rather than fixing them.
