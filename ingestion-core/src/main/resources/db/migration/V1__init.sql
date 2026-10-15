CREATE TABLE IF NOT EXISTS services (
    service_name TEXT PRIMARY KEY,
    display_name TEXT,
    environment  TEXT NOT NULL DEFAULT 'production',
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS users (
    id BIGSERIAL PRIMARY KEY,
    username VARCHAR(50) UNIQUE NOT NULL,
    password_hash VARCHAR(255) NOT NULL,
    role VARCHAR(20) NOT NULL DEFAULT 'ROLE_VIEWER',   -- ROLE_VIEWER | ROLE_OPERATOR | ROLE_ADMIN
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS anomaly_thresholds (
    service_name TEXT PRIMARY KEY,
    error_rate_threshold DOUBLE PRECISION NOT NULL DEFAULT 0.05,
    p99_latency_threshold_ms DOUBLE PRECISION NOT NULL DEFAULT 1500.0,
    window_seconds INT NOT NULL DEFAULT 60,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
INSERT INTO anomaly_thresholds (service_name, error_rate_threshold, p99_latency_threshold_ms, window_seconds)
VALUES ('__default__', 0.05, 1500.0, 60) ON CONFLICT (service_name) DO NOTHING;

CREATE TABLE IF NOT EXISTS refresh_tokens (
    id BIGSERIAL PRIMARY KEY,
    token_hash VARCHAR(64) NOT NULL UNIQUE,
    user_id BIGINT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    expires_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    revoked BOOLEAN NOT NULL DEFAULT FALSE,
    replaced_by VARCHAR(64)
);
CREATE INDEX IF NOT EXISTS idx_refresh_tokens_hash ON refresh_tokens(token_hash);
CREATE INDEX IF NOT EXISTS idx_refresh_tokens_expires ON refresh_tokens(expires_at);

CREATE TABLE IF NOT EXISTS audit_logs (
    id BIGSERIAL PRIMARY KEY,
    principal VARCHAR(100) NOT NULL,
    action VARCHAR(100) NOT NULL,
    target_resource VARCHAR(200) NOT NULL,
    result VARCHAR(500) NOT NULL,
    client_ip VARCHAR(50) NOT NULL,
    timestamp TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_audit_logs_timestamp ON audit_logs(timestamp);
