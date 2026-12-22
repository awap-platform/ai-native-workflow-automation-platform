-- Device tokens for mobile PUSH delivery (issue 632).
CREATE TABLE device_tokens (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL,
    user_id UUID NOT NULL,
    platform VARCHAR(20) NOT NULL,
    token_hash VARCHAR(64) NOT NULL,
    token_ciphertext TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    last_seen_at TIMESTAMPTZ NOT NULL,
    revoked_at TIMESTAMPTZ,
    CONSTRAINT uq_device_tokens_tenant_hash UNIQUE (tenant_id, token_hash),
    CONSTRAINT ck_device_tokens_hash CHECK (token_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT ck_device_tokens_platform CHECK (platform IN ('ANDROID', 'IOS', 'WEB'))
);

CREATE INDEX idx_device_tokens_user_active
    ON device_tokens (tenant_id, user_id, last_seen_at DESC)
    WHERE revoked_at IS NULL;

CREATE INDEX idx_device_tokens_revoked
    ON device_tokens (tenant_id, revoked_at)
    WHERE revoked_at IS NOT NULL;

ALTER TABLE device_tokens ENABLE ROW LEVEL SECURITY;
ALTER TABLE device_tokens FORCE ROW LEVEL SECURITY;
CREATE POLICY device_tokens_isolation ON device_tokens
    USING (tenant_id = current_setting('awap.tenant_id', true)::uuid)
    WITH CHECK (tenant_id = current_setting('awap.tenant_id', true)::uuid);
