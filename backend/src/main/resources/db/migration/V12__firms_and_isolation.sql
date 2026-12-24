-- Multi-firm tenancy. Every CA firm is one organisation. Isolation is enforced by PostgreSQL row-level security:
-- authenticated requests run as role taxpilot_app with app.org_id set, so any query (JPA or JDBC) only sees its own firm.

ALTER TABLE organisations ADD COLUMN status VARCHAR(20) NOT NULL DEFAULT 'ACTIVE';
ALTER TABLE organisations ADD CONSTRAINT ck_org_status CHECK (status IN ('ACTIVE','SUSPENDED'));
ALTER TABLE organisations ADD COLUMN is_platform BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE organisations ADD COLUMN contact_email VARCHAR(254);
ALTER TABLE organisations ADD COLUMN contact_phone VARCHAR(20);
ALTER TABLE organisations ADD COLUMN max_users INT NOT NULL DEFAULT 25;
ALTER TABLE organisations ADD COLUMN max_clients INT NOT NULL DEFAULT 500;
ALTER TABLE organisations ADD COLUMN suspended_reason VARCHAR(300);
ALTER TABLE organisations ADD COLUMN updated_at TIMESTAMPTZ NOT NULL DEFAULT now();
UPDATE organisations SET is_platform = TRUE, max_users = 10000, max_clients = 100000 WHERE id = '00000000-0000-0000-0000-000000000001';

CREATE FUNCTION app_org() RETURNS uuid AS $$
    SELECT nullif(current_setting('app.org_id', true), '')::uuid
$$ LANGUAGE sql STABLE;

DO $$ BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'taxpilot_app') THEN
        CREATE ROLE taxpilot_app NOLOGIN NOBYPASSRLS;
    END IF;
    EXECUTE format('GRANT taxpilot_app TO %I', current_user);
END $$;
GRANT USAGE ON SCHEMA public TO taxpilot_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO taxpilot_app;
GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA public TO taxpilot_app;
ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO taxpilot_app;
ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT USAGE, SELECT ON SEQUENCES TO taxpilot_app;
REVOKE ALL ON flyway_schema_history FROM taxpilot_app;
REVOKE INSERT, UPDATE, DELETE ON organisations, permissions, gst_rate_slabs FROM taxpilot_app;

-- Adds the firm column (if missing), then an isolation policy. The column defaults to the caller's firm, and is
-- NOT NULL, so an insert outside a firm context fails instead of landing in the wrong firm.
-- Existing rows get the original firm through a constant default, which does not fire row triggers.
CREATE FUNCTION app_isolate(t regclass) RETURNS void AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_attribute WHERE attrelid = t AND attname = 'organisation_id' AND NOT attisdropped) THEN
        EXECUTE format('ALTER TABLE %s ADD COLUMN organisation_id UUID NOT NULL DEFAULT %L REFERENCES organisations (id)',
                       t, '00000000-0000-0000-0000-000000000001');
    END IF;
    EXECUTE format('ALTER TABLE %s ALTER COLUMN organisation_id SET DEFAULT app_org()', t);
    EXECUTE format('ALTER TABLE %s ENABLE ROW LEVEL SECURITY', t);
    EXECUTE format('CREATE POLICY firm_isolation ON %s USING (organisation_id = app_org()) WITH CHECK (organisation_id = app_org())', t);
END $$ LANGUAGE plpgsql;

SELECT app_isolate(t::regclass) FROM unnest(ARRAY[
    'users','clients','client_status_history','client_contacts','client_addresses','gst_registrations','bank_accounts',
    'documents','ledger_accounts','accounting_periods','journal_sequences','journal_entries','journal_entry_lines',
    'organisation_settings','parties','invoice_series','invoice_sequences','invoices','invoice_lines',
    'bank_statement_imports','bank_transactions','recurring_journals','recurring_journal_lines','audit_logs']) AS t;
-- Events before sign-in (e.g. unknown user) have no firm.
ALTER TABLE audit_logs ALTER COLUMN organisation_id DROP NOT NULL;
CREATE INDEX ix_audit_org ON audit_logs (organisation_id, occurred_at DESC);
CREATE INDEX ix_users_org ON users (organisation_id);

ALTER TABLE organisations ENABLE ROW LEVEL SECURITY;
CREATE POLICY own_firm ON organisations FOR SELECT USING (id = app_org());

-- Two firms may serve the same taxpayer, so a GSTIN is unique within a firm, not across the platform.
ALTER TABLE gst_registrations DROP CONSTRAINT gst_registrations_gstin_key;
ALTER TABLE gst_registrations ADD CONSTRAINT ux_gst_registration_gstin UNIQUE (organisation_id, gstin);

-- System roles are shared and read-only; firms may add their own roles.
ALTER TABLE roles ADD COLUMN organisation_id UUID REFERENCES organisations (id);
UPDATE roles SET organisation_id = '00000000-0000-0000-0000-000000000001' WHERE NOT system_role;
ALTER TABLE roles DROP CONSTRAINT roles_code_key;
CREATE UNIQUE INDEX ux_roles_code ON roles (COALESCE(organisation_id, '00000000-0000-0000-0000-000000000000'), code);
ALTER TABLE roles ADD CONSTRAINT ck_role_owner CHECK (system_role = (organisation_id IS NULL));
ALTER TABLE roles ENABLE ROW LEVEL SECURITY;
CREATE POLICY role_read ON roles FOR SELECT USING (organisation_id IS NULL OR organisation_id = app_org());
CREATE POLICY role_insert ON roles FOR INSERT WITH CHECK (organisation_id = app_org());
CREATE POLICY role_update ON roles FOR UPDATE USING (organisation_id = app_org()) WITH CHECK (organisation_id = app_org());
CREATE POLICY role_delete ON roles FOR DELETE USING (organisation_id = app_org());
ALTER TABLE role_permissions ENABLE ROW LEVEL SECURITY;
CREATE POLICY rp_read ON role_permissions FOR SELECT USING (EXISTS (SELECT 1 FROM roles r WHERE r.id = role_id));
CREATE POLICY rp_insert ON role_permissions FOR INSERT
    WITH CHECK (EXISTS (SELECT 1 FROM roles r WHERE r.id = role_id AND r.organisation_id = app_org()));
CREATE POLICY rp_delete ON role_permissions FOR DELETE
    USING (EXISTS (SELECT 1 FROM roles r WHERE r.id = role_id AND r.organisation_id = app_org()));
ALTER TABLE user_roles ENABLE ROW LEVEL SECURITY;
CREATE POLICY ur_all ON user_roles USING (EXISTS (SELECT 1 FROM users u WHERE u.id = user_id))
    WITH CHECK (EXISTS (SELECT 1 FROM users u WHERE u.id = user_id));

-- Platform operator permissions: only held by staff of the platform organisation.
INSERT INTO permissions (id, code, module, description) VALUES
    (gen_random_uuid(), 'PLATFORM_FIRMS',     'platform', 'Create, limit and suspend CA firms'),
    (gen_random_uuid(), 'TAX_RULES_WRITE',    'platform', 'Draft tax rule versions, rates and amendments'),
    (gen_random_uuid(), 'PLATFORM_BROADCAST', 'platform', 'Send announcements to all firms');
UPDATE permissions SET module = 'platform', description = 'Review and approve tax rule versions' WHERE code = 'TAX_RULES_APPROVE';
DELETE FROM role_permissions WHERE permission_id = (SELECT id FROM permissions WHERE code = 'TAX_RULES_APPROVE');

INSERT INTO roles (id, code, name, description, system_role) VALUES
    (gen_random_uuid(), 'PLATFORM_ADMIN', 'Platform administrator', 'Runs the platform: firms, tax rules, announcements', TRUE),
    (gen_random_uuid(), 'TAX_EXPERT', 'Tax rules expert', 'Drafts and approves tax rules for every firm', TRUE);
INSERT INTO role_permissions (role_id, permission_id)
SELECT r.id, p.id FROM roles r JOIN permissions p ON p.module = 'platform' WHERE r.code = 'PLATFORM_ADMIN';
INSERT INTO role_permissions (role_id, permission_id)
SELECT r.id, p.id FROM roles r JOIN permissions p ON p.code IN ('TAX_RULES_WRITE','TAX_RULES_APPROVE') WHERE r.code = 'TAX_EXPERT';

-- Existing administrators run the platform; existing partners keep reviewing tax rules.
INSERT INTO user_roles (user_id, role_id)
SELECT DISTINCT ur.user_id, p.id FROM user_roles ur JOIN roles a ON a.id = ur.role_id AND a.code = 'ADMIN' CROSS JOIN roles p
WHERE p.code = 'PLATFORM_ADMIN';
INSERT INTO user_roles (user_id, role_id)
SELECT DISTINCT ur.user_id, p.id FROM user_roles ur JOIN roles a ON a.id = ur.role_id AND a.code = 'PARTNER' CROSS JOIN roles p
WHERE p.code = 'TAX_EXPERT' ON CONFLICT DO NOTHING;
