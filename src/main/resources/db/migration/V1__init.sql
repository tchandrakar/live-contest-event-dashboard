-- Live contest leaderboard schema.
--
-- Ordering rule, applied identically here, in EntryOrdering and in RankIndex:
--   1. higher score first
--   2. then lower seq first  (server-assigned, strictly increasing per contest)
--   3. then lower user_id first
--
-- `seq` rather than `submitted_at` is the tie-break key. It is assigned from a
-- per-contest AtomicLong at the instant the request is admitted, which makes
-- ordering immune to wall-clock steps (ARCHITECTURE-REVIEW F11) and collision
-- free at 10k submits/s, where millisecond timestamps would collapse the
-- tie-break onto user_id (F12). `submitted_at` is still stored, for display
-- and audit only.

CREATE TABLE contest (
    contest_id            text        PRIMARY KEY,
    name                  text        NOT NULL,
    starts_at             timestamptz NOT NULL,
    ends_at               timestamptz NOT NULL,
    grace_window_seconds  integer     NOT NULL DEFAULT 5
                                      CHECK (grace_window_seconds >= 0),
    -- Only two stored values. OPEN -> FINAL is the single durable transition
    -- and the only one that must survive a restart. SCHEDULED / RUNNING /
    -- GRACE / FINALISING are derived from the clock at read time, so no
    -- scheduler write is needed to keep them true, and there is no
    -- intermediate state a crash can strand (ARCHITECTURE-REVIEW F3).
    phase                 text        NOT NULL DEFAULT 'OPEN'
                                      CHECK (phase IN ('OPEN', 'FINAL')),
    finalised_at          timestamptz,
    created_at            timestamptz NOT NULL DEFAULT now(),

    CHECK (ends_at > starts_at)
);

CREATE TABLE contest_entry (
    contest_id   text        NOT NULL REFERENCES contest (contest_id) ON DELETE CASCADE,
    user_id      text        NOT NULL,
    score        integer     NOT NULL CHECK (score BETWEEN 0 AND 1000000),
    seq          bigint      NOT NULL,
    submitted_at timestamptz NOT NULL,
    attempt_time timestamptz NOT NULL,

    -- One row per player. No submission history: only the best attempt counts
    -- and no versions are kept (ARCHITECTURE.md D7).
    PRIMARY KEY (contest_id, user_id)
)
-- contest_entry is update-heavy: every improvement rewrites the row. Leave
-- free space on each page so updates can stay HOT and the ranking index does
-- not bloat (ARCHITECTURE-REVIEW F2 error C).
WITH (fillfactor = 70);

-- The ordering rule as an index. Postgres supports per-column direction
-- directly, so no generated neg_score column is needed (F13).
CREATE INDEX contest_entry_rank_idx
    ON contest_entry (contest_id, score DESC, seq ASC, user_id ASC);

ALTER TABLE contest_entry SET (
    autovacuum_vacuum_scale_factor = 0.02,
    autovacuum_analyze_scale_factor = 0.02
);

-- Final standings are written once, to their own table, by an INSERT ... SELECT.
-- Materialising final_rank as a column on contest_entry would rewrite all 100k
-- rows of the hot table inside one transaction (ARCHITECTURE-REVIEW F14).
CREATE TABLE contest_result (
    contest_id text    NOT NULL REFERENCES contest (contest_id) ON DELETE CASCADE,
    user_id    text    NOT NULL,
    rank       integer NOT NULL,
    score      integer NOT NULL,

    PRIMARY KEY (contest_id, user_id)
);

CREATE INDEX contest_result_rank_idx
    ON contest_result (contest_id, rank ASC);
