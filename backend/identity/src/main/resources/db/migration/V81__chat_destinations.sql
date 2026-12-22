-- Tenant chat destinations for Slack and Teams webhooks (issue 634).
CREATE TABLE chat_destinations (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL,
    channel VARCHAR(20) NOT NULL,
    name VARCHAR(120) NOT NULL,
    webhook_ciphertext TEXT NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    created_by UUID,
    updated_by UUID,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    deleted_at TIMESTAMPTZ,
    CONSTRAINT ck_chat_destinations_channel CHECK (channel IN ('SLACK', 'TEAMS')),
    CONSTRAINT ck_chat_destinations_name CHECK (length(trim(name)) > 0)
);

CREATE UNIQUE INDEX uq_chat_destinations_tenant_name
    ON chat_destinations (tenant_id, lower(name))
    WHERE deleted_at IS NULL;

CREATE INDEX idx_chat_destinations_tenant_channel
    ON chat_destinations (tenant_id, channel, created_at)
    WHERE deleted_at IS NULL AND enabled = TRUE;

ALTER TABLE chat_destinations ENABLE ROW LEVEL SECURITY;
ALTER TABLE chat_destinations FORCE ROW LEVEL SECURITY;
CREATE POLICY chat_destinations_isolation ON chat_destinations
    USING (tenant_id = current_setting('awap.tenant_id', true)::uuid)
    WITH CHECK (tenant_id = current_setting('awap.tenant_id', true)::uuid);
