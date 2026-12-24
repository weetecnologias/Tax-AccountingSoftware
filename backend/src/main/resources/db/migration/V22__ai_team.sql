-- The AI team: four specialists check one client's records, discuss, and a coordinator sums up. People decide.
CREATE TABLE team_runs (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organisation_id UUID NOT NULL REFERENCES organisations (id),
    client_id       UUID NOT NULL REFERENCES clients (id),
    question        VARCHAR(1000),
    period_from     DATE NOT NULL,
    period_to       DATE NOT NULL,
    status          VARCHAR(10) NOT NULL DEFAULT 'QUEUED' CHECK (status IN ('QUEUED','RUNNING','DONE','PARTIAL','FAILED')),
    use_ai          BOOLEAN NOT NULL,
    step            VARCHAR(200),
    checked         JSONB NOT NULL DEFAULT '[]',
    conclusion      JSONB,
    error           VARCHAR(500),
    created_by      UUID NOT NULL REFERENCES users (id),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    finished_at     TIMESTAMPTZ
);
SELECT app_isolate('team_runs');
CREATE INDEX ix_team_runs ON team_runs (client_id, created_at DESC);
CREATE UNIQUE INDEX ux_team_run_active ON team_runs (client_id) WHERE status IN ('QUEUED','RUNNING');

CREATE TABLE team_findings (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organisation_id UUID NOT NULL REFERENCES organisations (id),
    client_id       UUID NOT NULL REFERENCES clients (id),
    run_id          UUID NOT NULL REFERENCES team_runs (id) ON DELETE CASCADE,
    ref             VARCHAR(4) NOT NULL,
    check_code      VARCHAR(40) NOT NULL,
    specialist      VARCHAR(12) NOT NULL CHECK (specialist IN ('ACCOUNTING','GST','INCOME_TAX','AUDIT')),
    severity        VARCHAR(6) NOT NULL CHECK (severity IN ('HIGH','MEDIUM','LOW')),
    title           VARCHAR(200) NOT NULL,
    detail          TEXT NOT NULL,
    evidence        JSONB NOT NULL,
    affects         JSONB NOT NULL,
    link            VARCHAR(300),
    fingerprint     VARCHAR(64) NOT NULL,
    decision        VARCHAR(10) NOT NULL DEFAULT 'OPEN' CHECK (decision IN ('OPEN','TASK','DISMISSED')),
    decision_note   VARCHAR(500),
    decided_by      UUID REFERENCES users (id),
    decided_at      TIMESTAMPTZ,
    work_item_id    UUID REFERENCES work_items (id) ON DELETE SET NULL,
    UNIQUE (run_id, ref),
    CHECK (decision <> 'DISMISSED' OR decision_note IS NOT NULL)
);
SELECT app_isolate('team_findings');
CREATE INDEX ix_team_findings ON team_findings (client_id, fingerprint);

-- What each AI was sent and what it answered. Nothing here changes the books.
CREATE TABLE team_messages (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organisation_id UUID NOT NULL REFERENCES organisations (id),
    run_id          UUID NOT NULL REFERENCES team_runs (id) ON DELETE CASCADE,
    round           SMALLINT NOT NULL CHECK (round BETWEEN 1 AND 3),
    author          VARCHAR(12) NOT NULL CHECK (author IN ('ACCOUNTING','GST','INCOME_TAX','AUDIT','COORDINATOR')),
    ok              BOOLEAN NOT NULL,
    body            JSONB NOT NULL,
    sent            TEXT NOT NULL,
    model           VARCHAR(80),
    input_tokens    BIGINT NOT NULL DEFAULT 0,
    output_tokens   BIGINT NOT NULL DEFAULT 0,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (run_id, round, author)
);
SELECT app_isolate('team_messages');

INSERT INTO tax_rules (code, name, category, kind) VALUES ('IT.CASH_LIMITS', 'Limits on cash payments and receipts', 'INCOME_TAX', 'VALUES');
INSERT INTO tax_rule_versions (rule_id, version_no, effective_from, applies_to, legal_reference, official_source, change_note, parameters, test_cases, status)
SELECT id, 1, '2017-04-01', 'Business expenses paid in cash; cash received from one person', 's.40A(3), 40A(3A), 269ST (1961) and 2025 Act equivalents', 'Income-tax Act 1961',
 'Used only to point out entries for review. Payments for hiring goods carriages have a higher limit, which is not applied here.',
 '{"expensePerDay":"10000","receipt":"200000"}', '[{"input":{"field":"expensePerDay"},"expect":"10000"}]', 'IN_REVIEW' FROM tax_rules WHERE code = 'IT.CASH_LIMITS';
