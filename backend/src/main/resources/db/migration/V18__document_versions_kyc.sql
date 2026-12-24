-- Newer copies of the same document, and the identity papers a firm keeps for each client.

ALTER TABLE documents
    ADD COLUMN group_id        UUID,
    ADD COLUMN version_no      INT NOT NULL DEFAULT 1,
    ADD COLUMN current_version BOOLEAN NOT NULL DEFAULT true;
UPDATE documents SET group_id = id;
ALTER TABLE documents ALTER COLUMN group_id SET NOT NULL;
CREATE UNIQUE INDEX ux_documents_version ON documents (group_id, version_no);
CREATE UNIQUE INDEX ux_documents_current ON documents (group_id) WHERE current_version;

CREATE TABLE kyc_items (
    id              UUID PRIMARY KEY,
    organisation_id UUID         NOT NULL DEFAULT app_org() REFERENCES organisations (id),
    client_id       UUID         NOT NULL REFERENCES clients (id),
    item            VARCHAR(40)  NOT NULL,
    label           VARCHAR(150),                      -- only for items a firm adds itself
    status          VARCHAR(20)  NOT NULL CHECK (status IN ('PENDING','RECEIVED','VERIFIED','NOT_APPLICABLE')),
    document_id     UUID REFERENCES documents (id),
    note            VARCHAR(500),
    expires_on      DATE,
    updated_by      UUID         NOT NULL REFERENCES users (id),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    verified_by     UUID REFERENCES users (id),
    verified_at     TIMESTAMPTZ,
    UNIQUE (client_id, item),
    CHECK (status <> 'VERIFIED' OR (document_id IS NOT NULL AND verified_by IS NOT NULL)),
    CHECK (status <> 'NOT_APPLICABLE' OR note IS NOT NULL)
);
SELECT app_isolate('kyc_items');
