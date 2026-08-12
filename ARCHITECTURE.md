# Live Contest Leaderboard — Architecture

> **Last verified:** 2026-08-12 against `leaderboard-interview.pdf` plus the change list of 2026-08-12. **No implementation exists yet**; nothing here has been verified against code.
> **Re-verify when:** the first implementation lands · a second application node is introduced · the coalescing window or grace window changes · Postgres stops being single-node · or the peak-load figure is measured rather than assumed.
> **Status:** Current — design ahead of code. Version 2: Postgres-backed, supersedes the pure in-memory v1.

**Primary reader:** a backend engineer in their first week, about to make their first change.
**The five questions this document answers:** What is a contest entry and who ranks whom? Where does the truth live now that there is a database and a cache? What makes a best-score merge safe at 10,000 writes a second? How stale can a rank be, and does the player notice? What happens to a submission that arrives after the contest ends?

---

## What this is and who uses it

A contest runs for a fixed window. **Players** play through a game client, which submits each attempt's score; only a player's *best* attempt counts, and there is no history of the others. **Spectators** watch a public board that refreshes every 30 seconds. A **player** also checks their own rank, which is usually far outside the visible top of the board. A **contest organiser** opens the contest and sets the moment it ends, after which the board freezes and is published as the result.

The system's job is to answer three questions inside one second each, while up to 10,000 submissions a second are still landing: who are the top N right now, where does this one player sit, and is this submission still allowed. A contest can hold 100,000+ participants.

This runs as a **single local node with no authentication** — a deliberate scope decision, not an oversight. Both facts are load-bearing in the design below, and both are the first things that change if this ever faces real users.

## Three things it must not get wrong

1. **Never lose a submission that was made in time.** The attempt is gone and cannot be reconstructed — there is no submission history to replay from. This is what the acknowledge-after-commit rule in *The write path* exists to enforce, and it is the requirement most at risk from the batching this design needs.
2. **Never report an ordering the rule does not produce.** Ties resolve by `submittedAt`, then by `userId`, identically on every read. A board that reorders equal entries between two refreshes looks rigged, and a contest that looks rigged is over.
3. **Never accept a score into a finalised contest.** The final board *is* the result. A late write silently changes a published outcome and nobody notices until a player disputes it.

---

## Forcing table

| Force | Value | Label |
|---|---|---|
| Peak write load | **10,000 submits/s** | Known fact — stated 2026-08-12 |
| Peak read load | ~3,300 `getMyRank`/s + ~3,300 `getLeaderboard`/s (100k participants ÷ 30 s poll) | **Assumption A1** — derived, not measured |
| Data volume | 1 row per player per contest, ~64 B → ~7 MB per 100k contest | Assumption A2 |
| Engineers / teams | 1 / 1 | Known fact |
| p95 latency budget, critical path | **< 1 s**, all three operations | Known fact — stated SLA |
| Availability target | None stated; best-effort, single node | Assumption A3 |
| Long-running or resource-skewed work | None. Every operation is sub-second. | Known fact |
| Isolation demands | None — no auth, local setup | Decision |
| Deploy independence demands | None — one person, one deployable | Known fact |
| Existing estate | Greenfield. Postgres chosen; single application node. | Known fact |

**Binding constraints: (A) 10,000 writes/s against one Postgres primary, and (B) single node with a 1 s SLA.**

Every non-obvious element below traces to one of those two. Nothing else in this table is doing any work — team size, data volume, availability and isolation all sit far below any threshold that would change the shape.

## Pattern selection

**Deployable-unit budget: 1.** One engineer, one team, one host. The split-trigger table fires **zero** triggers: no deploy contention (one pipeline, one person), no resource skew (nothing runs longer than ~30 ms), no availability asymmetry, no regulatory isolation, no runtime constraint, no flaky dependency. Load alone is explicitly not a trigger.

So the deployment shape is settled without a matrix: **one deployable**. The real question is the *interaction* pattern on the write edge, because binding constraint A cannot be met by the obvious approach. That is what gets scored.

| Criterion | W | A: request-per-transaction upsert | B: in-process coalescing + group commit | C: queue in front of Postgres |
|---|---|---|---|---|
| Fit: 10k writes/s on one Postgres | 3 | **1** — 10k individual commits means 10k WAL fsyncs/s, roughly 5-10x what a single node sustains | **5** — 10k submissions collapse into ~10 multi-row statements/s | 4 — decouples arrival from write, but the drain rate is still the same Postgres |
| Fit: single node, 1 s SLA | 3 | 4 — lowest latency per request when it works at all | **5** — adds ~100 ms of window, leaving 87% headroom | 2 — a queue that absorbs a burst acknowledges before durability, or blocks anyway |
| Operational cost | 1 | 5 | 4 — one new internal component, no new infrastructure | 2 — a broker to run on a local box, plus DLQ ownership |
| Time to first release | 1 | 5 | 4 | 2 |
| Reversibility | 1 | 5 | 5 — delete the coalescer, revert to per-request upsert | 3 |
| Estate fit | 1 | 5 | 5 | 2 |
| **Total** | | **35** | **51** | **27** |

**Recommended: one deployable, layered internally, with in-process write coalescing and group commit on the submit edge.** Decision.

**Rejected:**

- **Request-per-transaction upsert** — rejected by binding constraint A. It is otherwise the right answer and remains the correct design below roughly 1,000 submits/s; the build order below ships it as stage 1 precisely because it is the honest baseline.
- **Queue in front of Postgres** — rejected on force, not taste. A broker moves the arrival spike off the database but the drain rate is unchanged, so it buys burst absorption we do not need at the cost of durability ambiguity (when exactly is the player acknowledged?) and an operational surface one person on a laptop should not own.
- **CQRS with a projected read model** — vetoed by the pattern catalogue: the load is index-shaped and served by a covering index, and players expect read-your-own-writes on `getMyRank`.
- **Event sourcing / submission history** — vetoed by requirement #4, which explicitly says no versions of a submit are kept. Consequence recorded as **D7**.

**Note the coalescer is not optional at 10k/s, for a second reason.** Postgres refuses a multi-row `INSERT ... ON CONFLICT DO UPDATE` that touches the same conflict key twice in one statement. Batching submissions therefore *requires* collapsing them to one row per `(contestId, userId)` first — which is exactly the best-score merge. The performance mechanism and the domain rule turn out to be the same operation.

---

## Architecture at a glance

### System context

```mermaid
flowchart LR
  classDef person fill:#e8eaf6,stroke:#3f51b5,color:#1a237e
  classDef system fill:#1168bd,stroke:#0b4884,color:#fff
  classDef ext fill:#999,stroke:#6b6b6b,color:#fff

  Player["Contest Player<br/>[person]<br/>plays attempts, checks own rank"]:::person
  Viewer["Spectator<br/>[person]<br/>watches the public board"]:::person
  Organiser["Contest Organiser<br/>[person]<br/>opens contests, sets endsAt"]:::person

  LB["<b>Live Contest Leaderboard</b><br/>ranks players in a timed contest<br/>100k+ participants, 10k submits/s peak"]:::system

  GameClient["Game / Quiz Client<br/>[external, unauthenticated]<br/>emits score submissions with attemptTime"]:::ext

  Player -->|"plays attempts — in-app"| GameClient
  GameClient -->|"submitScore — HTTP, sync, at-least-once, may arrive out of order"| LB
  Viewer -->|"reads top-N — HTTP, sync, 30s poll"| LB
  Player -->|"reads own rank — HTTP, sync, 30s poll"| LB
  Organiser -->|"creates contest with endsAt — HTTP, sync"| LB
```

> Legend: solid = synchronous. Blue = our system, grey = third party.

| External system | Direction | Protocol | Volume | If unavailable | Data crossing |
|---|---|---|---|---|---|
| Game / Quiz Client | In | HTTP | 10k submits/s peak *(Known fact)* | No submissions arrive. The board holds its last state and stays fully readable — we are the passive party and need no degradation logic. | `userId`, `score`, `attemptTime` |

The client is the only external system and it is **unauthenticated and untrusted**. It supplies `userId` and `attemptTime`, both on trust. `submittedAt` is *not* client-supplied — the server stamps it, which is what makes the tie-break unspoofable. See **D2** and *Open question O1*.

### Containers

```mermaid
flowchart TB
  classDef app fill:#1168bd,stroke:#0b4884,color:#fff
  classDef store fill:#2e7d32,stroke:#1b5e20,color:#fff
  classDef cache fill:#ef6c00,stroke:#e65100,color:#fff
  classDef ext fill:#999,stroke:#6b6b6b,color:#fff

  GameClient["Game / Quiz Client<br/>[external]"]:::ext
  Browser(["Spectator or player browser"])

  subgraph proc["Single JVM process — one local host, no replicas"]
    Web["leaderboard-web<br/>[static HTML + fetch]<br/>owns the 30s poll loop and the rendered board"]:::app
    API["leaderboard-api<br/>[Java 21, embedded HTTP server]<br/>owns submitScore, getLeaderboard, getMyRank"]:::app
    Coal["SubmissionCoalescer<br/>[in-process, 100ms window]<br/>owns batching and the best-per-user collapse"]:::app
    Cache[("Local caches<br/>[ConcurrentHashMap, heap]<br/>owns cached rank 5min TTL and cached top-N 5s TTL")]:::cache
  end

  PG[("leaderboard-db<br/>[PostgreSQL, single node]<br/>SOURCE OF TRUTH for every entry and every rank")]:::store

  GameClient -->|"POST scores — HTTP, sync, 10k/s peak"| API
  Browser -->|"GET the page — HTTP, sync"| Web
  Web -->|"GET leaderboard and myrank — HTTP, sync, 30s poll"| API
  API -->|"hands off submission — in-process, sync, awaits commit"| Coal
  Coal -->|"multi-row conditional upsert — JDBC, sync, ~10 statements/s"| PG
  API -->|"rank count and top-N queries — JDBC, sync, on cache miss only"| PG
  API -->|"reads and invalidates — in-process, sync"| Cache
  Coal -->|"refreshes submitter entry after commit — in-process, sync"| Cache
```

> Legend: solid = synchronous. Blue = code, green = durable store, orange = volatile cache, grey = third party. There is no broker and no async plane: every edge here is a blocking call, and the only queueing is the 100 ms coalescing window.

**Why this shape.** One deployable because zero split triggers fired. Postgres as the single source of truth because durability is now required and because — pleasingly — an indexed count answers `getMyRank` in milliseconds, which is the exact problem the v1 in-memory skip list could not solve without a hand-written order-statistic index. The cache exists only to keep read *volume* off Postgres, never to hold truth: **every value in the cache is derivable from Postgres, and Postgres wins every disagreement by definition.** The coalescer exists solely because of binding constraint A and would be deleted at lower load.

The cost is stated plainly: Postgres is a **single hard dependency and a single point of failure**, so the system's availability ceiling is exactly Postgres's availability. Accepted for a local setup.

| Container | Tech | Owns | Scaling unit | Datastores |
|---|---|---|---|---|
| `leaderboard-api` | Java 21, embedded HTTP server | The three operations and their ordering guarantees | Threads in one JVM; **cannot scale out** — see D5 | leaderboard-db, local caches |
| `SubmissionCoalescer` | In-process, single flusher thread per contest | Collapsing a 100 ms window of submissions to one row per player and committing them as one statement | One flusher thread per active contest | leaderboard-db (exclusive writer) |
| `Local caches` | `ConcurrentHashMap` in heap | Cached rank (5 min TTL) and cached top-N (5 s TTL) — **derived data only** | Heap, ~15 MB per 100k contest | — |
| `leaderboard-db` | PostgreSQL, single node | Source of truth for every entry, every rank and contest lifecycle | Single primary | — |
| `leaderboard-web` | Static HTML + `fetch` | The 30 s poll loop and the rendered table | None; static | — |

### Inside `leaderboard-api`

```mermaid
flowchart TB
  classDef port fill:#5c6bc0,stroke:#3949ab,color:#fff
  classDef domain fill:#1168bd,stroke:#0b4884,color:#fff
  classDef adapter fill:#7b1fa2,stroke:#4a148c,color:#fff

  subgraph apiBox["leaderboard-api [Java 21]"]
    Ctrl["LeaderboardController<br/>[HTTP]<br/>owns request mapping, validation, the error envelope"]:::port
    Stamp["SubmissionGate<br/>[domain]<br/>owns the server stamp and the accept-or-reject decision"]:::domain
    Coal["SubmissionCoalescer<br/>[domain]<br/>owns the 100ms window and best-per-user collapse"]:::domain
    Phase["ContestPhase<br/>[domain]<br/>owns RUNNING then GRACE then FINALISING then FINAL"]:::domain
    RankSvc["RankService<br/>[domain]<br/>owns rank reads and the cache-or-database decision"]:::domain
    Repo["EntryRepository<br/>[JDBC adapter]<br/>owns the upsert, the rank count and the top-N query"]:::adapter
  end

  Ctrl --> Stamp
  Ctrl --> RankSvc
  Stamp --> Phase
  Stamp --> Coal
  Coal --> Repo
  RankSvc --> Repo
  RankSvc --> Phase
```

> Arrows point inward, from the HTTP port through the domain to the JDBC adapter. Nothing in the domain imports the controller or JDBC types.

---

## The two timestamps

This is the part most likely to be misread, so it is stated before anything uses it. There are **two** times on a submission and they do different jobs:

| Field | Set by | Used for | Not used for |
|---|---|---|---|
| `attemptTime` | The **client**, when the player actually made the attempt | **Eligibility only** — was this attempt made inside the contest window? | Ranking. It is spoofable and never touches the ordering. |
| `submittedAt` | The **server**, stamped at request receipt before any validation | **Ranking** — the tie-break between equal scores. Also the hard cutoff for accepting writes at all. | Deciding whether the attempt was in-window; a slow network would then punish an honest player. |

A submission is accepted if and only if **both** hold:

```
attemptTime  <= contest.endsAt                        -- the attempt was made in time
submittedAt  <= contest.endsAt + graceWindow (5 s)    -- and it reached us in time to still be counted
```

The first condition is what requirement #5 asks for: a player who pressed submit at 11:59:59.9 is not punished for a network hop. The second is what makes *must-not-get-wrong #3* enforceable — without a hard arrival cutoff the board is never actually final.

**Read the consequence carefully, because it bounds the promise:** `attemptTime` protects a player only within the 5-second grace. An in-time attempt whose request takes 6 seconds to arrive is still rejected. **The graceWindow, not `attemptTime`, is what really decides whether "on time is never lost" holds** — and 5 seconds is a tight budget for a network round trip on a poor connection. Tracked as *Open question O2*.

Two clock hazards this creates, both handled at the gate rather than left implicit:

- **`attemptTime` in the future**, from a client whose clock runs fast. Rejected if `attemptTime > submittedAt + 2 s` skew tolerance — otherwise a fast clock silently converts a late attempt into an eligible one.
- **`attemptTime` far in the past**, from a client that backdates on purpose. Because the tie-break ignores `attemptTime` entirely, backdating buys nothing except sneaking an out-of-window attempt in during the 5-second grace. Bounded abuse, accepted with no auth. See **O1**.

## The ordering rule

One rule, applied identically in the database, the cache and the UI:

1. **higher `score` first** — `score` is a bounded integer, `0 .. 1_000_000`, validated at the gate
2. then **earlier `submittedAt` first** (server-stamped)
3. then **lower `userId` first**

Because `userId` is unique per entry this is a **total order** — no two entries ever compare equal, so ranks are dense and unique with no shared positions.

**How that order becomes an index.** The first key sorts descending and the second ascending, which blocks a direct row-value comparison. The schema stores a generated `neg_score = -score` column so all three keys sort ascending, and then the whole ordering is one composite index and one tuple comparison:

```sql
CREATE TABLE contest_entry (
  contest_id   text        NOT NULL,
  user_id      text        NOT NULL,
  score        integer     NOT NULL CHECK (score BETWEEN 0 AND 1000000),
  neg_score    integer     GENERATED ALWAYS AS (-score) STORED,
  submitted_at timestamptz NOT NULL,
  attempt_time timestamptz NOT NULL,
  final_rank   integer,                       -- NULL until the contest finalises
  PRIMARY KEY (contest_id, user_id)           -- one row per player. No history. See D7.
);

CREATE INDEX contest_entry_rank_idx
  ON contest_entry (contest_id, neg_score, submitted_at, user_id);
```

`score` being bounded is what makes `neg_score` safe — there is no overflow edge at `Integer.MIN_VALUE` because the domain never reaches it.

## Key flows

### The write path — submitScore

```mermaid
sequenceDiagram
    autonumber
    participant Client as Game Client
    participant Ctrl as LeaderboardController
    participant Gate as SubmissionGate
    participant Coal as SubmissionCoalescer
    participant PG as leaderboard-db

    Client->>Ctrl: POST scores with userId, score, attemptTime
    Ctrl->>Gate: stamp and admit
    Note over Gate: submittedAt = server clock, stamped HERE —<br/>before validation, so queueing never eats the grace

    alt score outside 0..1000000, or attemptTime more than 2s ahead of submittedAt
        Gate-->>Ctrl: Invalid
        Ctrl-->>Client: 400 INVALID_SUBMISSION
        Note over Client: terminal — do not retry
    else attemptTime after endsAt, or submittedAt after endsAt plus 5s
        Gate-->>Ctrl: Late
        Ctrl-->>Client: 409 CONTEST_CLOSED with endsAt
        Note over Client: terminal — do not retry
    else admitted
        Gate->>Coal: offer entry to the open 100ms window
        Coal->>Coal: collapse to one row per userId, keeping the best by EntryOrdering
        Note over Coal: duplicates and out-of-order arrivals die here —<br/>a worse entry is dropped, never sent to the database

        Coal->>PG: one multi-row INSERT ON CONFLICT DO UPDATE ... WHERE better
        Note over PG: row lock per player. The WHERE on DO UPDATE makes<br/>the merge conditional, so a lost update is impossible<br/>even across two coalescer batches.

        alt commit succeeds
            PG-->>Coal: committed and durable
            Coal->>Coal: refresh the submitter cached entry, drop the cached top-N
            Coal-->>Ctrl: Accepted
            Ctrl-->>Client: 202 accepted
            Note over Client: acknowledged only AFTER commit —<br/>this is what makes must-not-get-wrong 1 true
        else Postgres unavailable or statement times out at 2s
            PG-->>Coal: error
            Coal-->>Ctrl: Unavailable
            Ctrl-->>Client: 503 with Retry-After
            Note over Client: safe to retry — the merge is idempotent,<br/>but submittedAt will be restamped later. See F4.
        end
    end
```

Three things carry the whole correctness argument for concurrent writes:

1. **The conditional upsert is the lock.** `ON CONFLICT (contest_id, user_id) DO UPDATE ... WHERE (new key) < (existing key)` takes a Postgres row lock on that player and overwrites only on a strict improvement. Two concurrent batches touching the same player serialise on that row; a lost update is not possible. No application-level lock exists anywhere in this design, which is a large simplification over v1.
2. **The coalescer is a correctness component, not just a throughput one.** It must collapse to one row per player before the statement is built, because Postgres rejects a statement that hits the same conflict key twice. The collapse *is* the best-score merge.
3. **Acknowledge after commit, never before.** The player is told 202 only once the row is durable. This costs ~100 ms of window and is the single reason requirement #5 survives batching. Any future change that acknowledges earlier silently breaks *must-not-get-wrong #1*.

**Latency budget (p95, against the 1 s SLA):**

| # | Hop | p95 |
|---|---|---|
| 1 | HTTP accept, parse, validate | 3 ms |
| 2 | Server stamp + phase check (cached) | 1 ms |
| 3 | Wait for the open coalescing window to close | 95 ms |
| 4 | Multi-row upsert of ~1,000 rows, including WAL fsync | 30 ms |
| 5 | Cache refresh + response | 3 ms |
| | **Total** | **132 ms against 1,000 ms — 87% headroom** |

### The read path — getMyRank

```mermaid
sequenceDiagram
    autonumber
    participant Web as leaderboard-web
    participant Rank as RankService
    participant Cache as Local rank cache
    participant PG as leaderboard-db

    Web->>Rank: GET myrank for u42, 30s poll
    Rank->>Cache: look up u42

    alt contest is FINAL
        Rank->>PG: SELECT final_rank WHERE contest_id and user_id
        PG-->>Rank: rank, single primary-key lookup
        Rank-->>Web: 200 rank and score, exact and permanent
        Note over Rank: after finalising, rank is a stored column —<br/>no counting, no cache, no staleness
    else cache MISS or entry older than 5 minutes
        Rank->>PG: SELECT COUNT(*)+1 WHERE tuple is better than u42 tuple
        Note over PG: index-only scan on contest_entry_rank_idx.<br/>Counts up to 100k index entries, 8ms typical, 20ms worst.
        PG-->>Rank: exact rank at this instant
        Rank->>Cache: store rank with a 5 minute TTL
        Rank-->>Web: 200 rank, score, computedAt
    else cache HIT within 5 minutes
        Rank-->>Web: 200 rank, score, computedAt
        Note over Web: the value may be up to 5 minutes old.<br/>computedAt is returned so the UI can say "as of 14:03"
    end
```

**What the cache does and does not promise.** The cached value is a **snapshot of a rank that was exact when computed**. It is refreshed when *this* player submits, but not when any of the other 99,999 players do — and rank is a function of the whole board, not of one row. So a cached rank drifts continuously, silently, and only downward in accuracy. It is returned with `computedAt` so the caller can display it honestly rather than as a live figure.

**Latency budget (p95):** HTTP 3 ms + cache miss 1 ms + rank count 20 ms + cache write 1 ms + response 2 ms = **27 ms against 1,000 ms — 97% headroom**. Per-request latency is comfortable; the exposure is aggregate CPU, covered in *Risks* R1.

`getLeaderboard` is not diagrammed because it is the simple path: a 5-second-TTL cached top-N, refilled by one `ORDER BY ... LIMIT N` index scan (~2 ms). The short TTL collapses ~3,300 spectator polls per second into one query per five seconds while staying far fresher than the 30 s poll interval, so no spectator ever sees a value the cache made stale.

### Contest lifecycle and the freeze

```mermaid
stateDiagram-v2
    [*] --> SCHEDULED: organiser creates the contest with startsAt and endsAt
    SCHEDULED --> RUNNING: server clock reaches startsAt
    RUNNING --> GRACE: server clock passes endsAt
    GRACE --> FINALISING: server clock passes endsAt plus graceWindow of 5s
    FINALISING --> FINAL: last coalescer batch committed and ranks materialised
    FINAL --> [*]

    note right of GRACE
      Lasts exactly 5 seconds. Accepts a submission only when
      attemptTime is at or before endsAt. Rejects everything else
      with CONTEST_CLOSED. Exists so an in-time attempt delayed
      by the network still counts.
    end note

    note right of FINALISING
      The state that prevents the finalisation race. New writes are
      already refused, but a coalescer batch may still be in flight.
      Wait for the flusher to drain, then materialise final_rank in
      one transaction. Expected duration under 500ms.
    end note

    note right of FINAL
      Irreversible. final_rank is a stored column, so getMyRank
      becomes a primary-key lookup and getLeaderboard an index scan.
      Rank caches are dropped — nothing is approximate any more.
    end note
```

**`FINALISING` exists to close a specific race.** Without it, finalisation reads the board while a coalescer batch is still uncommitted, and that batch's players are missing from a published result. The state machine makes the ordering explicit: refuse new writes → drain the in-flight batch → materialise ranks in one transaction → publish. Finalisation must not begin before `endsAt + graceWindow + coalescingWindow`, i.e. `endsAt + 5.1 s`.

```sql
BEGIN;
  UPDATE contest SET phase = 'FINAL' WHERE contest_id = $1;
  UPDATE contest_entry e SET final_rank = r.rn
    FROM (SELECT user_id,
                 ROW_NUMBER() OVER (ORDER BY neg_score, submitted_at, user_id) AS rn
          FROM contest_entry WHERE contest_id = $1) r
   WHERE e.contest_id = $1 AND e.user_id = r.user_id;
COMMIT;
```

---

## Data

| Dataset | Source of truth | Copies elsewhere | Staleness bound | Retention |
|---|---|---|---|---|
| Player best entry — `score`, `submittedAt`, `attemptTime` | **`contest_entry` in Postgres** | The coalescer's open window holds uncommitted candidates for ≤100 ms | ≤100 ms, and never acknowledged to the player until committed | Contest lifetime; durable across restart |
| Player rank | **Derived from `contest_entry` by count; stored in `final_rank` once FINAL** | Local rank cache | **Up to 5 minutes** while live; **exact and permanent** once FINAL | Cache: 5 min TTL. Column: durable |
| Top-N board | **Derived from `contest_entry` by index scan** | Local top-N cache | Up to 5 seconds | Cache: 5 s TTL |
| Contest lifecycle — `startsAt`, `endsAt`, phase | **`contest` in Postgres** | Phase cached in-process, 1 s TTL | 1 s | Durable |
| Submission history | **Does not exist** — see D7 | — | — | — |

**The rule that governs this whole table: nothing in the cache is truth.** Every cached value is derivable from Postgres, Postgres wins every disagreement, and dropping the entire cache costs latency and nothing else. This is why there is no reconciliation procedure and no split-brain risk — but it is *only* true while there is one node. See **D5**.

## Component contracts

### Component: SubmissionCoalescer

Deployable unit: `leaderboard-api` (in-process). Label: Decision. This is the new and riskiest component, so it gets the full contract.

1. **Responsibility** — Collapses a 100 ms window of submissions into one durable row per player.
   *Explicitly not responsible for:* deciding whether a submission is eligible (SubmissionGate does that before the window), or computing rank (RankService).

2. **Interfaces**

| Direction | Party | Protocol | Operation | Sync/Async | SLA |
|---|---|---|---|---|---|
| In | SubmissionGate | In-process call | `offer(entry)` — caller blocks until commit | Sync | p95 < 150 ms |
| Out | leaderboard-db | JDBC | multi-row conditional upsert | Sync | 2 s statement timeout |

3. **Dependencies**

| Dependency | Hard/Soft | If unavailable | Timeout |
|---|---|---|---|
| leaderboard-db | **Hard** | Fail the whole batch with 503 + `Retry-After`. Nothing is acknowledged, so nothing is silently lost. | 2 s statement timeout |

Availability ceiling: 1 hard dependency = exactly Postgres's availability. No degraded write path exists, deliberately — a degraded write that accepts without durability would break *must-not-get-wrong #1*.

4. **State ownership**

| Dataset | Store | Exclusive writer? | Readers |
|---|---|---|---|
| `contest_entry` | Postgres | **Yes** — the only writer in the system | RankService (read-only), finalisation job (writes `final_rank` only) |
| Open window buffer | Heap | Yes | — |

5. **Failure modes**

| Failure | Detection | Behaviour | Player sees |
|---|---|---|---|
| Postgres unavailable | JDBC exception | Whole batch fails, no acknowledgements issued | 503 + `Retry-After`, retry is safe |
| Statement exceeds 2 s | Statement timeout | Batch fails, window reopens | 503 |
| Arrivals exceed drain rate | Window buffer depth > 5,000 | **Shed load: 503 immediately rather than growing the buffer** | 503 under extreme burst |
| Crash between commit and acknowledgement | — | Row is durable but the player got no 202. Client retries; the conditional upsert makes the retry a no-op. | A retry that appears to succeed twice — harmless |
| Poison entry (unparseable) | Rejected at the gate | Never reaches the window | 400 |

6. **Concurrency model** — one flusher thread per active contest; request threads block on a future completed by the flusher. Shared mutable state is the open window buffer, protected by `ConcurrentHashMap.merge` keyed on `userId` — no global lock. Concurrency ceiling: request threads × 1 JVM against the JDBC pool. **The pool needs only ~2 connections per contest** because all writes funnel through one flusher, which is the second quiet benefit of coalescing.

7. **Transaction boundaries** — one batch = one transaction. Nothing spans two stores. The cache update happens strictly *after* commit and is best-effort; a failed cache write costs freshness, never correctness.

8. **Configuration** — runtime: `coalescingWindowMs` (default 100), `maxBatchRows` (5,000), `statementTimeoutMs` (2,000). Deploy-time: flusher thread count. No secrets.

9. **Observability** — RED on `offer()`; business metric **`submissions_committed_per_second`** and **`window_collapse_ratio`** (submissions in ÷ rows out — this is the one number that says whether coalescing is earning its complexity). Correlation by `contestId` + batch sequence. Alert: `p95 offer latency > 500 ms for 1 min`.

10. **Scaling model** — scales by window size, not instance count. First thing to break: **single-node Postgres write throughput at roughly 15-20 batches/s**, which at 5,000 rows per batch is far above the stated 10k/s. Second: the single flusher thread becomes CPU-bound building very large statements. Neither is measured — see **R2**.

### Component: RankService (compact)

**Responsibility** — Answers a player's current rank, choosing between cache and database. *Not responsible for* maintaining rank (there is nothing to maintain — rank is derived on read while live, and stored only at finalisation).
**Dependencies** — Postgres (**hard** on a cache miss, **soft** on a hit: a cache hit survives a database outage). Timeout 1 s.
**State ownership** — writes the rank cache only; **writes no durable state**, which is what keeps `contest_entry` to exactly one writer.
**Failure modes** — Postgres down + cache hit → serve the cached rank with its `computedAt`, degraded but honest. Postgres down + cache miss → 503. Cache cold at contest start → every player misses at once; see **R1**.
**Concurrency** — request-per-thread, no shared mutable state beyond the `ConcurrentHashMap`, which needs no external locking.
**Observability** — `rank_cache_hit_ratio` is the business metric; below ~90% the design's read arithmetic does not hold.

---

## Requirement coverage

| # | Requirement | Component / mechanism | Flow | Gap? |
|---|---|---|---|---|
| R1 | Higher score wins; ties by earlier `submittedAt`, then `userId` | `EntryOrdering` + `contest_entry_rank_idx` | The ordering rule | — |
| R2 | Many submits per player, only the best counts | Conditional `ON CONFLICT DO UPDATE ... WHERE` | Write path | — |
| R3 | Out-of-order and duplicated delivery | Same conditional upsert (**D3**) — worse entries are no-ops | Write path, collapse step | — |
| R4 | Correct under concurrent submits | Postgres row lock via conditional upsert | Write path | — |
| R5 | 100k+ participants, top-N must not rescan | `LIMIT N` index scan + 5 s top-N cache | Read path | — |
| R6 | Contest ends, scores freeze, clear late policy | `ContestPhase`, `FINALISING`, `final_rank` | Lifecycle | — |
| R7 | Thin webview | `leaderboard-web` | Containers | — |
| **N1** | Postgres primary, local `ConcurrentHashMap` cache | `leaderboard-db` + local caches | Containers, Data | — |
| **N2** | Poll every 30 s | `leaderboard-web` poll loop; top-N TTL 5 s sized under it | Read path | — |
| **N3** | `getMyRank` first from primary, then cache with 5 min TTL | `RankService` | getMyRank | — |
| **N4** | Best score only, no versions, rank updated in store and cache | Conditional upsert + post-commit cache refresh | Write path | **Partial — the cache refresh corrects only the submitter's rank, not the other players whose rank shifted. See F1.** |
| **N5** | `attemptTime` so an in-time submission is never lost | `SubmissionGate` eligibility rule | The two timestamps | **Partial — bounded by the 5 s graceWindow, not by `attemptTime`. See F2.** |
| **N6** | No authentication | Omitted deliberately | Context | — |
| **N7** | `submittedAt` server-stamped, within `endsAt` ± grace | `SubmissionGate`, stamped at receipt | Write path | — |
| **N8** | Score is a bounded integer | `CHECK (score BETWEEN 0 AND 1000000)` + `neg_score` | Schema | — |
| **N9** | graceWindow = 5 s | `contest.grace_window` | Lifecycle | — |
| **N10** | SLA under 1 s | Both budgets: 132 ms and 27 ms | Both flows | — |

**Checked the reverse direction:** every component traces back to a requirement or a binding constraint. `SubmissionCoalescer` traces to binding constraint A only — at ≤1,000 submits/s it has no justification and should be deleted, which is exactly what the build order below encodes.

## Complexity justification

| Element | What forced it | What breaks if deleted |
|---|---|---|
| Postgres | Requirement N1; durability | Restart loses the contest — v1's accepted weakness, no longer accepted |
| `SubmissionCoalescer` | Binding constraint A (10k writes/s) **only** | Postgres sees 10k commits/s, roughly 5-10x a single node's fsync ceiling |
| `neg_score` generated column | The mixed sort direction in R1 | The rank count can no longer use a single index tuple comparison, and degrades to a filter over the whole contest |
| Rank cache, 5 min TTL | Requirement N3 + read arithmetic (3,300 reads/s) | 3,300 count queries/s instead of ~333 — roughly 10x the CPU. See R1 |
| Top-N cache, 5 s TTL | Read arithmetic | 3,300 index scans/s instead of 0.2/s |
| `FINALISING` state | The finalisation race | A published result silently omits the last in-flight batch |
| `attemptTime` | Requirement N5 | An honest player on a slow network loses an in-time attempt |

Nothing else exists. There is no queue, no broker, no read replica, no projection, no distributed anything — each was considered and each failed to name a trigger.

## Build order

**Stage 1 (shippable on its own).** Postgres, schema, the conditional upsert *per request* with no coalescer, `getMyRank` straight from the database with no cache, top-N by index scan, 30 s poll, contest lifecycle including `FINALISING`. This is correct at every load up to ~1,000 submits/s and is the whole system minus two optimisations. Every correctness property in this document already holds here.

**Stage 2.** Add the top-N cache (5 s). Smallest possible change, largest read-CPU saving, no correctness surface at all.

**Stage 3.** Add the rank cache (5 min TTL) and `computedAt` in the response. Introduces the first approximation in the system — hence third, once the exact version is known to work.

**Stage 4.** Add the `SubmissionCoalescer`. Last, because it is the only component that changes the durability story, and because stage 1 gives a measured baseline to prove the coalescer is actually needed.

## Decisions

| # | Decision | Status | Revisit when |
|---|---|---|---|
| D1 | Postgres is the single source of truth; the cache holds only derived data | Accepted | A cached value ever becomes unreproducible from Postgres — at which point the cache has become a database and needs its own durability story |
| D2 | Rank tie-break on server-stamped `submittedAt`, not client `attemptTime` | Accepted | Submissions arrive through a path where server receipt order stops reflecting attempt order — a proxy, a queue, or a second node |
| D3 | **No dedupe table.** Duplicates absorbed by the conditional upsert | Accepted | A submission gains a side effect beyond the board — audit, attempt counter, anti-cheat — at which point exactly-once matters |
| D4 | In-process coalescing with acknowledge-after-commit, not a broker | Accepted | Measured load falls below ~1,000/s (delete it) or above ~50k/s (a broker starts earning its cost) |
| D5 | Single node, local `ConcurrentHashMap` cache | Accepted | **A second node is added — this is the one that breaks first.** Two heap caches diverge instantly and two players get different ranks for the same board. The fix is Redis or per-node TTLs short enough to bound the divergence |
| D6 | No authentication | Accepted | The system is exposed to anyone. `userId` is taken on trust today, so any client can submit as any player |
| D7 | One row per player, no submission history | Accepted | A dispute must be investigated, or an anti-cheat signal needs the attempt sequence. Note this is a **one-way door**: history not written cannot be recovered later |

## Risks, assumptions and open questions

| # | Item | Label | Impact if wrong |
|---|---|---|---|
| R1 | 333 rank-count queries/s (post-cache) each scanning up to 100k index entries needs roughly 3 dedicated cores, on the same box already serving 10k writes/s | **Risk** | The 1 s SLA holds per request but the box saturates. The fix is a design change, not a tuning knob — see the review |
| R2 | No load test exists. Every throughput figure here is arithmetic, not measurement | **Risk** | The coalescing window, batch size and pool sizing are all unvalidated guesses |
| R3 | Cold-cache thundering herd: at contest start every player misses the rank cache within the same 30 s, and again every 5 minutes thereafter as TTLs expire together | **Risk** | Periodic 10x spikes in database CPU, synchronised by the uniform TTL |
| A1 | Read load derived as 100k ÷ 30 s; assumes every participant polls | **Assumption** | Read arithmetic and both cache TTLs are sized wrong |
| A2 | ~64 bytes per row, ~15 MB cache per contest | **Assumption** | Heap sizing for concurrent contests is wrong |
| A3 | No availability target stated | **Assumption** | Single-node Postgres may be unacceptable |
| O1 | With no auth, any client can submit as any `userId`. Bounded by the tie-break ignoring `attemptTime`, but not eliminated | **Open question** | Meaningless results if ever exposed |
| O2 | Is 5 s of grace enough for the worst real client network? | **Open question** | Requirement N5's promise silently fails for slow connections |
| O3 | Does the UI show `computedAt` next to a cached rank? | **Open question** | Players see a stale rank presented as live — see F3 |

## How to run it locally

*Planned — no implementation exists yet.*

```
docker compose up -d postgres     # single node, port 5432
./gradlew flywayMigrate           # creates contest, contest_entry, the rank index
./gradlew run                     # serves the API and the board on :8080

curl -X POST localhost:8080/contests/c1/scores \
     -d '{"userId":"u1","score":990,"attemptTime":"2026-08-12T10:00:00Z"}'
curl localhost:8080/contests/c1/leaderboard?limit=10
curl localhost:8080/contests/c1/rank/u1
```

**Source layout** *(planned)*:

```
src/main/java/.../leaderboard/
├── api/            # LeaderboardController, DTOs, validation, error envelope.
│                   # Rule: no ordering logic. An `if` about which score wins
│                   # belongs in domain/.
├── domain/
│   ├── Entry              # record: userId, score, submittedAt, attemptTime
│   ├── EntryOrdering      # THE comparator — must match contest_entry_rank_idx
│   ├── SubmissionGate     # server stamp + eligibility — N5, N7, N8
│   ├── SubmissionCoalescer# the 100ms window and best-per-user collapse — D4
│   ├── ContestPhase       # RUNNING / GRACE / FINALISING / FINAL
│   └── RankService        # cache-or-database decision — N3
├── persistence/    # EntryRepository (upsert, rank count, top-N), migrations.
│                   # Rule: the SQL ordering and EntryOrdering must agree.
│                   # If you change one, change both or ranks silently diverge.
└── web/            # index.html and the 30s fetch loop. Holds no state.

Import direction: api -> domain <- persistence.
```

**Where a change goes.** Adding a field to an entry touches: a Flyway migration, the `Entry` record, the upsert column list in `EntryRepository`, the request DTO and validation, the response mapper. If the field **participates in ranking**, it also touches `EntryOrdering`, `contest_entry_rank_idx`, the rank count query and the `ROW_NUMBER()` in finalisation — four places that must agree exactly, and the most likely source of a silent ordering bug.

## The four things a newcomer gets wrong here

1. **Treating the cache as state.** It holds derived values only. If you find yourself writing something to the cache that cannot be recomputed from Postgres, stop — you have just created a second source of truth.
2. **Acknowledging before commit.** Returning 202 from inside the coalescing window would make the write path look faster and would silently break the one promise the system makes about not losing an in-time submission.
3. **Changing `EntryOrdering` without changing the index and both queries.** The comparator exists in four places by necessity. They do not fail loudly when they disagree — the board just quietly ranks people wrongly.
4. **Assuming a cached rank is live.** It can be five minutes old while the board beside it is five seconds old. See finding F3.

## Confidence

**Medium-low, and lower than v1.** The correctness core is stronger: the conditional upsert removes application-level locking entirely, and Postgres makes `getMyRank` exact and cheap where v1's skip list could not. But three things are unproven. The 10,000/s figure is stated, not measured, and every derived number (window size, batch size, core count) rests on it. The read arithmetic in R1 suggests the box saturates before any single request breaches its SLA — which is the kind of failure a per-request latency budget does not catch. And the rank cache introduces a staleness the requirements ask for but the UI has no stated way to communicate. What would move this to High: a load test at 10k/s, and closing O2 and O3.

**A full adversarial review of this design — eleven findings, with fixes — is in [`ARCHITECTURE-REVIEW.md`](./ARCHITECTURE-REVIEW.md).** Findings referenced above as F1-F4 are defined there.
