CREATE TABLE IF NOT EXISTS findings (
    id               BIGSERIAL PRIMARY KEY,
    fingerprint      VARCHAR(64)  NOT NULL UNIQUE,
    source           VARCHAR(16)  NOT NULL,
    type             VARCHAR(40)  NOT NULL,
    severity         VARCHAR(16)  NOT NULL,
    status           VARCHAR(20)  NOT NULL,
    service          VARCHAR(200) NOT NULL,
    resource         TEXT         NOT NULL,
    title            VARCHAR(300) NOT NULL,
    summary          TEXT         NOT NULL,
    evidence         TEXT         NOT NULL DEFAULT '{}',
    sample_trace_ids TEXT         NOT NULL DEFAULT '',
    occurrences      BIGINT       NOT NULL DEFAULT 0,
    total_impact_ms  DOUBLE PRECISION NOT NULL DEFAULT 0,
    max_impact_ms    DOUBLE PRECISION NOT NULL DEFAULT 0,
    first_seen       TIMESTAMPTZ  NOT NULL,
    last_seen        TIMESTAMPTZ  NOT NULL,
    updated_by       VARCHAR(100),
    fix_action_id    VARCHAR(40)
);
CREATE INDEX IF NOT EXISTS idx_findings_status_last_seen ON findings (status, last_seen DESC);
