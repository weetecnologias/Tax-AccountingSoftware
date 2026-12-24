-- Second sign-in step, password reset links, shared rate limits and background jobs.

ALTER TABLE users ADD COLUMN mfa_secret_encrypted BYTEA;
ALTER TABLE users ADD COLUMN mfa_pending_encrypted BYTEA;
ALTER TABLE users ADD COLUMN mfa_enabled_at TIMESTAMPTZ;
-- Last accepted 30-second step, so one code cannot be used twice.
ALTER TABLE users ADD COLUMN mfa_last_step BIGINT;
ALTER TABLE users ADD COLUMN mfa_recovery_hashes TEXT;
ALTER TABLE users ADD COLUMN email_alerts BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE users ADD COLUMN last_alert_email_at TIMESTAMPTZ;
ALTER TABLE organisation_settings ADD COLUMN mfa_policy VARCHAR(12) NOT NULL DEFAULT 'OPTIONAL'
    CHECK (mfa_policy IN ('OPTIONAL','PRIVILEGED','ALL'));

CREATE TABLE password_resets (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organisation_id UUID NOT NULL REFERENCES organisations (id),
    user_id         UUID NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    token_hash      CHAR(64) NOT NULL UNIQUE,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at      TIMESTAMPTZ NOT NULL,
    used_at         TIMESTAMPTZ
);
CREATE INDEX ix_password_resets_user ON password_resets (user_id, created_at DESC);
SELECT app_isolate('password_resets');
REVOKE ALL ON password_resets FROM taxpilot_app;

-- One counter per caller, endpoint and minute, shared by every server. Losing it in a crash is harmless.
CREATE UNLOGGED TABLE rate_limits (key CHAR(64) NOT NULL, minute BIGINT NOT NULL, hits INT NOT NULL, PRIMARY KEY (key, minute));
CREATE INDEX ix_rate_limits_minute ON rate_limits (minute);
REVOKE ALL ON rate_limits FROM taxpilot_app;

CREATE TABLE jobs (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organisation_id UUID NOT NULL REFERENCES organisations (id),
    client_id       UUID REFERENCES clients (id),
    type            VARCHAR(40)  NOT NULL,
    title           VARCHAR(200) NOT NULL,
    payload         JSONB        NOT NULL DEFAULT '{}',
    status          VARCHAR(10)  NOT NULL DEFAULT 'QUEUED' CHECK (status IN ('QUEUED','RUNNING','DONE','FAILED')),
    attempts        INT          NOT NULL DEFAULT 0,
    max_attempts    INT          NOT NULL DEFAULT 5,
    run_at          TIMESTAMPTZ  NOT NULL DEFAULT now(),
    locked_until    TIMESTAMPTZ,
    progress        VARCHAR(200),
    result          JSONB,
    last_error      VARCHAR(500),
    created_by      UUID REFERENCES users (id),
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    finished_at     TIMESTAMPTZ
);
CREATE INDEX ix_jobs_due ON jobs (run_at) WHERE status IN ('QUEUED','RUNNING');
CREATE INDEX ix_jobs_org ON jobs (organisation_id, created_at DESC);
SELECT app_isolate('jobs');

INSERT INTO permissions (id, code, module, description) VALUES
    (gen_random_uuid(), 'PLATFORM_KEYS', 'platform', 'Re-encrypt stored data after the encryption key changes');
INSERT INTO role_permissions (role_id, permission_id)
SELECT r.id, p.id FROM roles r, permissions p WHERE r.code = 'PLATFORM_ADMIN' AND p.code = 'PLATFORM_KEYS';
