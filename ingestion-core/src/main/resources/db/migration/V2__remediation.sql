CREATE TABLE remediation_actions (
    id              VARCHAR(40)  PRIMARY KEY,
    incident_id     VARCHAR(64)  NOT NULL,
    target          TEXT         NOT NULL,
    action_type     VARCHAR(40)  NOT NULL,
    params          TEXT         NOT NULL DEFAULT '{}',     -- JSON
    diff            TEXT         NOT NULL DEFAULT '[]',     -- JSON [{field,before,after}]
    state           VARCHAR(24)  NOT NULL,
    policy_decision VARCHAR(20)  NOT NULL,
    policy_reasons  TEXT         NOT NULL DEFAULT '[]',
    proposed_by     VARCHAR(100) NOT NULL,
    decided_by      VARCHAR(100),
    expires_at      TIMESTAMPTZ,
    version         BIGINT       NOT NULL DEFAULT 0,        -- optimistic locking (multi-replica)
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE INDEX idx_rem_actions_incident ON remediation_actions(incident_id, created_at);
CREATE INDEX idx_rem_actions_pending  ON remediation_actions(state, updated_at)
    WHERE state IN ('AWAITING_APPROVAL', 'EXECUTING');

-- Idempotency: ένα ενεργό/επιτυχημένο action ανά (incident, target, action)
CREATE UNIQUE INDEX ux_rem_actions_dedup ON remediation_actions(incident_id, target, action_type)
    WHERE state IN ('PROPOSED', 'AWAITING_APPROVAL', 'APPROVED', 'EXECUTING', 'SUCCEEDED');

CREATE TABLE remediation_ledger (
    incident_id  VARCHAR(64)  NOT NULL,
    seq          INT          NOT NULL,
    action_id    VARCHAR(40)  NOT NULL,
    from_state   VARCHAR(32)  NOT NULL,
    to_state     VARCHAR(32)  NOT NULL,
    actor        VARCHAR(100) NOT NULL,
    payload_hash VARCHAR(64)  NOT NULL,
    prev_hash    VARCHAR(64)  NOT NULL,
    entry_hash   VARCHAR(64)  NOT NULL,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    PRIMARY KEY (incident_id, seq)       -- backstop: ποτέ δύο εγγραφές με το ίδιο seq
);

CREATE FUNCTION ledger_immutable() RETURNS trigger AS $$
BEGIN RAISE EXCEPTION 'remediation_ledger is append-only'; END $$ LANGUAGE plpgsql;

CREATE TRIGGER trg_ledger_immutable BEFORE UPDATE OR DELETE ON remediation_ledger
    FOR EACH ROW EXECUTE FUNCTION ledger_immutable();
