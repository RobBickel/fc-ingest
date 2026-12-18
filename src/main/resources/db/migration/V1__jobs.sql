-- Ingest jobs (docs/architecture.md §6.1d, decision 004). Claimed with FOR UPDATE SKIP LOCKED; a lease that runs out
-- (a worker that died) makes a running job claimable again.
CREATE TABLE jobs (
    id           TEXT PRIMARY KEY,
    source       TEXT        NOT NULL,
    path         TEXT        NOT NULL,
    size_bytes   BIGINT      NOT NULL,
    fingerprint  TEXT        NOT NULL UNIQUE,   -- source, path, size, file and sidecar dates: one job per version of a file
    status       TEXT        NOT NULL,          -- queued | running | done | failed
    step         TEXT,
    plan         TEXT,
    title_id     TEXT,
    attempts     INT         NOT NULL DEFAULT 0,
    error        TEXT,
    duration_sec DOUBLE PRECISION,
    timings      JSONB       NOT NULL DEFAULT '{}',
    run_after    TIMESTAMPTZ NOT NULL,
    lease_until  TIMESTAMPTZ,
    created_at   TIMESTAMPTZ NOT NULL,
    updated_at   TIMESTAMPTZ NOT NULL
);
CREATE INDEX jobs_ready   ON jobs (created_at) WHERE status IN ('queued', 'running');
CREATE INDEX jobs_listing ON jobs (created_at DESC, id DESC);
