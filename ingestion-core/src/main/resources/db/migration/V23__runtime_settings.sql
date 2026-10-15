CREATE TABLE IF NOT EXISTS app_settings (
    setting_key   VARCHAR(100) PRIMARY KEY,
    setting_value TEXT         NOT NULL,
    updated_by    VARCHAR(100),
    updated_at    TIMESTAMPTZ  NOT NULL DEFAULT now()
);

-- revoking all sessions of a user and the FK cascade scanned the whole table
CREATE INDEX IF NOT EXISTS idx_refresh_tokens_user ON refresh_tokens(user_id);

-- the row-level trigger blocks UPDATE/DELETE; TRUNCATE needs its own statement-level trigger
CREATE TRIGGER trg_ledger_no_truncate BEFORE TRUNCATE ON remediation_ledger
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_immutable();
