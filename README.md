# Live Contest Leaderboard

A single-node service that answers three questions about a running contest — **what is the top N**,
**what is my rank**, and **is this submission still allowed** — for contests with 100k+ participants,
inside a 1 second per-request SLA. Scores are best-only: a player has one row, and a submission
counts only if it beats what that player already had. The board stays exact while the contest is
live (no stale ranks, no shared positions), the deadline is enforced by the database rather than by
a cached in-process phase, and when the grace window closes the standings are frozen once, durably,
in a single transaction. One JVM (Java 21, virtual threads), one Postgres, no broker, no Redis.

---

## Quick start

One command, from a fresh clone:

```bash
./run.sh
```

That installs anything missing (JDK, Docker — asking first, and printing the exact command before it
runs), starts the Docker daemon, brings up Postgres, applies the schema, **loads 100,000
participants**, and serves the API and web UI on **<http://localhost:8080/>**.

The board is populated the moment it comes up — open <http://localhost:8080/> and watch
`demo-100k`. An empty leaderboard demonstrates nothing; the interesting behaviour here (a rank deep
in the pack, a top-N that must not rescan 100k rows, a tie-break that decides most of the board) only
shows up at scale.

```
seeded contest 'demo-100k' with 100000 participants in 1771 ms
```

Seeding runs **only when the contest has no entries**, so restarting is instant:

```
contest 'demo-100k' already holds 100000 entries — not seeding
```

The data is **generated from a fixed random seed**, not checked in as SQL: identical on every machine
and every run, without putting megabytes of `INSERT` statements in the repository or forcing the load
to happen unconditionally as a migration. Scores are deliberately coarse — ~2,000 distinct values
across 100,000 players, so roughly 50 players share each score and the tie-break decides most of the
board rather than a rare edge.

| Command | What it does |
| --- | --- |
| `./run.sh` | Install what's missing, start Postgres and the API, seed 100,000 participants |
| `./run.sh --seed 5000` | Same, with a smaller board |
| `./run.sh --no-seed` | Same, but start with an empty database |
| `./run.sh demo` | Also create a small 40-player contest and print curl commands for it |
| `./run.sh doctor` | Report what's installed and what isn't; changes nothing |
| `./run.sh install` | Install prerequisites only |
| `./run.sh test` | Run the full test suite |
| `./run.sh stop` | Stop Postgres, keeping its data |
| `./run.sh reset` | Stop Postgres and wipe its data, so the next start seeds again |

Set `LEADERBOARD_AUTO_INSTALL=1` to skip the install prompts in CI. A non-interactive shell refuses
to install rather than doing it silently.

<details>
<summary>Running it by hand instead</summary>

```bash
docker compose up -d postgres   # port 5432, db/user/password all "leaderboard"
./gradlew run                   # serves the API and the web UI on :8080
```

</details>

There is **no separate migrate step** — the app runs Flyway itself at startup, before it binds the
HTTP port. Starting against an empty database is the normal path.

### Create a contest

```bash
curl -sS -X POST localhost:8080/contests \
  -H 'Content-Type: application/json' \
  -d '{
        "contestId": "friday-quiz",
        "name": "Friday Quiz",
        "startsAt": "2026-08-12T10:00:00Z",
        "endsAt":   "2026-08-12T11:00:00Z",
        "graceWindowSeconds": 5
      }'
```

```json
{"contestId":"friday-quiz","name":"Friday Quiz","startsAt":"2026-08-12T10:00:00Z",
 "endsAt":"2026-08-12T11:00:00Z","graceWindowSeconds":5,"phase":"RUNNING","submitterCount":0}
```

`startsAt` may be omitted or null to start now; `graceWindowSeconds` defaults to 5.

### Submit a score

```bash
curl -sS -X POST localhost:8080/contests/friday-quiz/scores \
  -H 'Content-Type: application/json' \
  -d '{"userId":"u1","score":990,"attemptTime":"2026-08-12T10:30:00Z"}'
```

`200` with an **empty body**. Not `202`: the row is already committed when you get the response.
`attemptTime` is optional (defaults to server receipt time), and `submittedAt` is accepted as an
alias for it so the brief's `submitScore(contestId, userId, score, submittedAt)` signature maps
straight onto the endpoint. Re-sending the same score, or an older/worse one, is also a `200` —
it simply does not win. That is how duplicate and out-of-order delivery are absorbed.

### Read the board

```bash
curl -sS 'localhost:8080/contests/friday-quiz/leaderboard?limit=10'
```

```json
{"contestId":"friday-quiz","phase":"RUNNING","computedAt":"2026-08-12T10:30:04Z","submitterCount":3,
 "offset":0,"limit":10,"hasMore":false,
 "entries":[{"userId":"u1","score":990,"rank":1},
            {"userId":"u7","score":990,"rank":2},
            {"userId":"u3","score":875,"rank":3}]}
```

`limit` defaults to 10 and is clamped to 100; `limit=0` or negative is a `400`. `offset` defaults to
0, so the board is pageable to the very bottom:

```bash
curl -sS 'localhost:8080/contests/demo-100k/leaderboard?offset=99975&limit=25'   # the last page of 100,000
```

Use `hasMore` rather than a short page to decide whether there is a next page — a short page is
ambiguous, since it can mean the end of the board *or* a `limit` clamp.

### Read one player's rank

```bash
curl -sS localhost:8080/contests/friday-quiz/rank/u1
```

```json
{"userId":"u1","score":990,"rank":1,"outOf":3,"phase":"RUNNING"}
```

`outOf` is the number of **submitters**, not the number of participants — a lurker who never
submitted is not in the denominator, and gets a `404 ENTRY_NOT_FOUND`.

### See who is around you

A rank on its own is meaningless at scale: "47,231" tells you nothing about whether the next player
up is one point ahead or ten thousand. This returns the slice of the board centred on a player.

```bash
curl -sS 'localhost:8080/contests/demo-100k/rank/player50000/around?window=2'
```

```json
{"contestId":"demo-100k","phase":"RUNNING","userId":"player50000","rank":7036,"score":930000,
 "outOf":100000,
 "entries":[{"userId":"player45310","score":930000,"rank":7034},
            {"userId":"player47103","score":930000,"rank":7035},
            {"userId":"player50000","score":930000,"rank":7036},
            {"userId":"player50378","score":930000,"rank":7037},
            {"userId":"player55084","score":930000,"rank":7038}]}
```

`window` defaults to 5 and is clamped to 1–50. It clamps at both ends of the board rather than
running off it.

### Find a player

```bash
curl -sS 'localhost:8080/contests/demo-100k/players?q=player999&limit=5'
```

A prefix match on the leading columns of the primary key, so it is an index scan rather than a table
scan. `LIKE` metacharacters in `q` are escaped, so a query of `%` matches players literally called
`%` rather than turning into a full scan. `matches` is the number **returned**, not the number that
exist — the query is capped.

### End a contest early

```bash
curl -sS -X POST localhost:8080/contests/friday-quiz/close
```

Sets `endsAt` to now, which moves the contest into `GRACE`. It deliberately does **not** freeze the
board on the spot: in-flight in-time attempts still land, and the scheduler materialises the
standings when the grace window closes. Finalising immediately would discard exactly the submissions
the grace window exists to protect.

### Everything else

| Method | Path | Purpose |
|---|---|---|
| `GET` | `/contests` | All contests |
| `GET` | `/contests/{id}` | One contest, or `404` |
| `GET` | `/healthz` | `{"status":"ok"}` |
| `GET` | `/`, `/index.html` | Web UI |

Every failure returns the same envelope, `{"code":"...","message":"..."}`, where `code` is a
`RejectionReason`:

| Code | HTTP |
|---|---|
| `INVALID_SUBMISSION` | 400 (also: unparseable JSON, bad path/query param) |
| `CONTEST_NOT_FOUND`, `ENTRY_NOT_FOUND` | 404 |
| `CONTEST_NOT_STARTED`, `CONTEST_CLOSED` | 409 |
| `STORE_UNAVAILABLE` | 503, with `Retry-After: 1` |
| `INTERNAL` | 500 |

---

## Project structure

Standard MVC layering, with a strict dependency direction: **controller → service → repository**.
`model` is depended on by everything and depends on nothing.

```
src/main/java/com/contest/leaderboard/
├── controller/   HTTP handling and routing only — no business rules
│   ├── LeaderboardController   route dispatch, status mapping, the error envelope
│   └── HttpApi                 server bootstrap, virtual-thread executor, static UI
├── service/      business rules and coordination
│   ├── LeaderboardService      the write path, the read paths, finalisation
│   ├── SubmissionGate          validation, the server stamp, the attemptTime clamp
│   ├── ContestRuntimeRegistry  per-contest in-heap state, rebuilt from the database
│   ├── TopNCache               5s top-N cache, bounded and sliced in memory
│   └── ContestLifecycleScheduler   drives finalisation on a timer
├── repository/   SQL, and the connection/transaction boundary
│   ├── Database                pool, migrations, inTransaction/withConnection
│   ├── ContestRepository       contest rows, and the FOR SHARE / FOR UPDATE locks
│   └── EntryRepository         the conditional upsert, top-N, index rebuild
├── model/        what the board is made of
│   ├── Contest, ContestPhase, Entry, RankedEntry, ContestRuntime
│   ├── EntryOrdering           THE ordering rule
│   └── RankIndex               the Fenwick tree that answers "what is my rank"
├── dto/          the wire representation, in and out
├── exception/    LeaderboardException, RejectionReason — no HTTP knowledge
├── util/         MonotonicClock, Json
└── config/       Config
```

The layering matters most in one place: the ordering rule, the Fenwick index and the submission gate
carry the whole correctness argument, and none of them can see an `HttpExchange` or a `Connection`.
That is why they are unit-testable without a database or a server, and why the integration tests only
have to cover the things that are genuinely database facts.

**Where a change goes.** Adding a field to an entry touches a Flyway migration, the `Entry` record,
the upsert column list in `EntryRepository`, the request DTO and the response mapper. If the field
**participates in ranking**, it also touches `EntryOrdering`, `contest_entry_rank_idx`, the
`ORDER BY` in `findTopLive`, the `ROW_NUMBER()` in finalisation, and `RankIndex` — places that must
agree exactly, and which fail silently rather than loudly when they don't.

---

## How it works

### One ordering rule, in three places

```
score DESC, seq ASC, userId ASC
```

`seq` is a per-contest monotonic counter assigned when a request is admitted. Because `userId` is
unique, this is a **total order** — no two entries ever compare equal, so ranks are dense and unique
with no shared positions. The rule is written out identically in `EntryOrdering` (the comparator),
`contest_entry_rank_idx` (the index), and the `ROW_NUMBER()` in finalisation. They do not fail
loudly when they disagree; the board just ranks people wrongly. Change one, change all three.

### The conditional upsert is the concurrency primitive

There is no application-level lock on the write path. "Keep the better score" is one statement:

```sql
INSERT INTO contest_entry (contest_id, user_id, score, seq, submitted_at, attempt_time)
VALUES (?, ?, ?, ?, ?, ?)
ON CONFLICT (contest_id, user_id) DO UPDATE
   SET score = EXCLUDED.score, seq = EXCLUDED.seq,
       submitted_at = EXCLUDED.submitted_at, attempt_time = EXCLUDED.attempt_time
 WHERE EXCLUDED.score > contest_entry.score
    OR (EXCLUDED.score = contest_entry.score AND EXCLUDED.seq < contest_entry.seq)
RETURNING score, seq;
```

Postgres takes a row lock per player, so concurrent submissions for the same player serialise on
that row and cannot lose an update. A returned row means the submission won. **No returned row is
success, not an error** — it is exactly how a duplicate delivery, a retry, or a stale re-send is
absorbed without a dedupe table.

### Live rank comes from a Fenwick tree, not from the database

Each contest holds a `RankIndex` in heap: a Fenwick (binary indexed) tree over the bounded score
domain `0..1_000_000`, plus each player's current placement. `rankOf(userId)` is `O(log S)` — about
twenty array operations, exact, and live. `getMyRank` never issues `COUNT(*)` and never reads a
cached rank. The tree is rebuilt from `contest_entry` on first touch of a contest (and after a
restart) by `EntryRepository.loadInto`, which also returns the max `seq` so the counter resumes
where it left off.

The index is only ever updated **after** the transaction commits, and only with the placement the
upsert actually returned. Nothing enters the in-heap view that is not already durable.

### The freeze is a database barrier, not a timer

`submitScore` runs one transaction:

1. `SELECT ... FOR SHARE` on the contest row — missing row means `CONTEST_NOT_FOUND`
2. reject if the contest is already `FINAL`
3. take the next `seq`, then `SubmissionGate.admit` (stamp, validate, clamp, phase checks)
4. the conditional upsert
5. commit — *then* apply the placement to the `RankIndex` and invalidate the top-N cache

Share locks do not conflict with each other, so submitters never serialise against one another.
Finalisation takes `FOR UPDATE` on the same row, which waits for every in-flight submitter to commit
and blocks new ones from starting. That single lock upgrade is the whole freeze: there is no window
in which a write commits after the standings were computed.

### Finalisation is one transaction, with timer-driven recovery

`finaliseIfDue` locks the contest `FOR UPDATE`, returns `false` if it is already final or not yet
past `endsAt + graceWindow`, writes `contest_result` with a single
`INSERT ... SELECT ROW_NUMBER() OVER (ORDER BY score DESC, seq ASC, user_id ASC)`, marks the contest
`FINAL`, and commits. Because it is one transaction there is no intermediate `FINALISING` row a
crash can strand — a crash rolls the whole thing back.

`ContestLifecycleScheduler` ticks on a timer and calls it; `recoverPendingFinalisations()` runs at
startup and finds every `OPEN` contest already past its barrier. A contest with no traffic after
`endsAt` still finalises, because nothing about the transition depends on a request arriving.

Once `FINAL`, reads switch to `contest_result`: the board is an index scan on
`contest_result_rank_idx` and `getMyRank` is a primary-key lookup.

---

## Design decisions worth knowing

| Decision | Why | Review finding |
|---|---|---|
| **No write coalescer.** Every request is its own transaction. | The coalescer existed to avoid "10k commits = 10k fsyncs", which is false — Postgres has native group commit, and `commit_delay`/`commit_siblings` widen it deliberately (both set in `docker-compose.yml`). It was a userspace reimplementation of a shipped feature, and it dragged in restamping-on-retry, all-1000-or-nothing batch failure, and common-mode latency for a whole batch. | F5 (with F1, F9, F10 attached) |
| **Fenwick tree instead of `COUNT(*)` + a rank cache.** | The count scans `rank − 1` index entries, so the *median* player is near the worst case; the cache that was supposed to fix it saved only on the mean of a bimodal distribution and left the peak unchanged. Worse, a TTL'd rank cache can tell two players they are both rank 7, and show a player `score: 990, rank: 41201` after an improvement. Score is a bounded integer — the review's own point — so an exact live index costs ~4 MB and less code than the approximate stale one. | F2, F4, F8 |
| **Tie-break on server-assigned `seq`, not `submitted_at`.** | Millisecond timestamps collide ~10 deep per millisecond at high submit rates, collapsing the tie-break onto `userId` so `u1` systematically beats `u99999`. Wall clocks also step: an NTP correction can invert the order of two submissions received 100 ms apart. `seq` comes from a per-contest `AtomicLong`, so receipt order is preserved exactly and equal keys never occur. `submitted_at` is still stored, for display and audit only. | F11, F12 (and F1) |
| **`attemptTime` is clamped, not rejected.** `effective = min(attemptTime, submittedAt)`. | The `attemptTime > submittedAt + 2s` skew rule permanently killed *every* submission from an honest player whose phone clock ran fast — terminal 400s, no history to recover from. Clamping gives zero false rejections and a fast clock still cannot buy eligibility, because the clamped value can never exceed server receipt time. Backdating buys nothing either, since `attemptTime` never touches ordering. | F7 |
| **Final standings go to their own table (`contest_result`).** | Materialising `final_rank` as a column would rewrite all 100k rows of the hot table in one transaction — 100k dead tuples, 100k index entries, and row locks held on the live table throughout. `INSERT ... SELECT` into a fresh table has none of that, and the FINAL read path is then a clean two-column lookup. | F14 |
| **The freeze is `FOR SHARE` / `FOR UPDATE` on the contest row.** | The original design enforced the deadline only through an in-process phase cache with a 1 second TTL — a post-final write could be admitted by a stale cache entry, and the finalisation snapshot could miss a transaction committing underneath it. Row locks make the barrier real and make finalisation's ordering against writers strict. | F3 |
| **No `neg_score` column; `score DESC` in the index instead.** | Mixed sort directions only block the row-value comparison *syntax*, not the index. The longhand `WHERE` above uses `(contest_id, score DESC, seq ASC, user_id ASC)` perfectly well, at four fewer bytes per row and one fewer place the ordering must be kept in sync. | F13 |
| **`limit` is clamped to 100; the top-N cache holds one deep list per contest and slices it.** | An unauthenticated `?limit=100000` was a free 100k-row scan, and keying the cache on `limit` would have shredded the hit rate. | F14 |
| **`200` with an empty body on submit, not `202`.** | `202 Accepted` advertises "not durable yet", which is the exact misreading to avoid — the write is committed before the response is written. The brief's `submitScore` returns `void`. | P3 |

---

## Relationship to the design docs

Three documents, in order:

1. **[`ARCHITECTURE.md`](./ARCHITECTURE.md)** — the v2 design. Read it for the problem framing, the
   forcing table, the pattern selection, and the decision log. Its *mechanisms* are partly obsolete.
2. **[`ARCHITECTURE-REVIEW.md`](./ARCHITECTURE-REVIEW.md)** — an adversarial review of that design.
   Verdict: **REJECT**, three P0s. Findings are numbered F1–F14 and are cited by number throughout
   this README and in the code comments.
3. **This implementation** — the corrected design, i.e. what the review said to build instead.

What the code does differently from `ARCHITECTURE.md`:

| `ARCHITECTURE.md` says | The code does | Why |
|---|---|---|
| `SubmissionCoalescer` batches submissions in a 100 ms window | Per-request conditional upsert; **no coalescer exists, and none should be added** | F5 |
| `getMyRank` counts rows in Postgres | In-heap Fenwick `RankIndex`, exact and live | F2 |
| Rank cache, 5 minute TTL, `ConcurrentHashMap` | Deleted. Only a short-TTL top-N cache remains, bounded and explicitly invalidated | F4, F8 |
| Tie-break on `submittedAt` | Tie-break on monotonic `seq` | F11, F12 |
| `attemptTime > submittedAt + 2s` → terminal 400 | Clamp to `min(attemptTime, submittedAt)` | F7 |
| `neg_score` generated column | `score DESC` in the composite index | F13 |
| `final_rank` column on `contest_entry` | Separate `contest_result` table | F14 |
| Phase enforced by an in-process cache; `FINALISING` a stored state | Phase derived from the clock; freeze enforced by row locks; only `OPEN`/`FINAL` are stored | F3 |
| Submit returns `202 Accepted` | `200`, empty body, after commit | P3 |
| No component owns clock-driven transitions | `ContestLifecycleScheduler` + startup `recoverPendingFinalisations()` | F3 |

Kept unchanged, because the review tried to break them and could not: the conditional upsert as the
concurrency primitive, acknowledge-after-commit, and the single-deployable topology.

---

## Running the tests

```bash
./gradlew test
```

The suite is **160 tests**: 95 unit tests that need nothing, and 65 integration tests that run
against a real Postgres.

| Suite | Covers |
|---|---|
| `ConcurrentSubmitIT` | No lost updates across 50 threads on one player; dense 1..n ranks across 200 concurrent players; the in-heap index still agreeing with the database after a write storm |
| `IdempotencyAndOrderingIT` | Duplicate and out-of-order delivery changing nothing |
| `ContestLifecycleIT` | The grace window, the freeze barrier, finalisation and startup recovery |
| `PaginationAndSearchIT` | Pages that never overlap and concatenate back to one large page; neighbourhood clamping; `LIKE` metacharacters neutralised |
| `HttpApiIT` | Routing, status codes, the error envelope and JSON shapes, driven over a real socket |
| `DemoDataSeederIT` | Seeding idempotency, the flag, determinism, score clustering |

The integration tests use **Testcontainers** and need a working Docker daemon — they start their own
throwaway Postgres 16 container and do not touch the `docker compose` database. Without Docker they
fail at container startup (Testcontainers cannot find a Docker environment); the pure domain tests
(`RankIndex`, `EntryOrdering`, `SubmissionGate`, `Contest`) need nothing and still run.

Note that no load test exists. Any throughput figure in the design docs is arithmetic, not
measurement — including the 10,000 submits/s peak that the original design was shaped around.

---

## Configuration

All settings come from the environment, read once by `Config.fromEnv()`. The name of each variable
is `LEADERBOARD_` followed by the field name in upper snake case. Defaults match
`docker-compose.yml`, so an unconfigured local run works as-is.

| Variable | Default | What it does |
|---|---|---|
| `LEADERBOARD_JDBC_URL` | `jdbc:postgresql://localhost:5432/leaderboard` | Postgres connection URL |
| `LEADERBOARD_DB_USER` | `leaderboard` | Database user |
| `LEADERBOARD_DB_PASSWORD` | `leaderboard` | Database password |
| `LEADERBOARD_POOL_SIZE` | `16` | HikariCP maximum pool size |
| `LEADERBOARD_HTTP_PORT` | `8080` | HTTP listen port |
| `LEADERBOARD_TOPN_TTL_SECONDS` | `5` | Staleness bound on the live top-N board. Ranks from `getMyRank` are never cached, so this bounds the board only |
| `LEADERBOARD_MAX_LIMIT` | `100` | Upper clamp on `?limit=` and the depth of the cached list |
| `LEADERBOARD_LIFECYCLE_TICK_SECONDS` | `1` | How often the scheduler looks for contests due to finalise |
| `LEADERBOARD_SEED_ON_START` | `true` | Load demo data at startup when the contest is empty |
| `LEADERBOARD_SEED_CONTEST_ID` | `demo-100k` | Id of the seeded contest |
| `LEADERBOARD_SEED_PARTICIPANTS` | `100000` | How many players to generate |

Two more are read by `run.sh` rather than by the app:

| Variable | Default | What it does |
|---|---|---|
| `LEADERBOARD_DB_PORT` | `5432` | Port Postgres binds to on the host |
| `LEADERBOARD_AUTO_INSTALL` | unset | Set to `1` to install prerequisites without prompting |

`--seed [N]` and `--no-seed` are shorthand for the two seeding variables above.

```bash
LEADERBOARD_HTTP_PORT=9090 LEADERBOARD_JDBC_URL=jdbc:postgresql://db:5432/leaderboard ./gradlew run
```

---

## Known limitations

**Single node.** The `RankIndex` lives in the JVM heap, so a second application node would have its
own copy and two players could be told different things about the same board. Running more than one
node needs either a shared index or sticky routing that pins a contest to one node. Postgres remains
the source of truth in every case — the in-heap index is derived and rebuildable from a single scan,
so this is a scaling limitation, not a durability one.

**No authentication.** `userId` is taken entirely on trust. Any client can submit as any player, and
nothing rate-limits a caller. Do not expose this to an untrusted network as-is.

**No submission history.** One row per player, best attempt only. Superseded attempts are
overwritten and are not recorded anywhere. This is a **one-way door**: history that was never
written cannot be reconstructed later, so a dispute, an audit, or an anti-cheat signal that needs
the attempt sequence would require a schema change *before* the contest it is meant to cover.

**Unbounded contest retention.** `contest_entry` and `contest_result` grow monotonically; there is
no archival or partition-detach path for finished contests.
