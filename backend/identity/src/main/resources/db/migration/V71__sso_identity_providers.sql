-- Phase 3 enterprise identity: tenant-scoped SSO providers, federated identities, one-time
-- authorization state (state/nonce/PKCE/request id) and the SAML assertion replay guard.
--
-- No client secret is stored here. A provider row carries `client_secret_ref`, the name of the
-- environment/Vault property that holds the secret, so the credential never reaches the database.

CREATE TABLE sso_providers (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL,
    protocol VARCHAR(16) NOT NULL,
    display_name VARCHAR(200) NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    issuer TEXT NOT NULL DEFAULT '',
    authorization_endpoint TEXT NOT NULL DEFAULT '',
    token_endpoint TEXT NOT NULL DEFAULT '',
    jwks_uri TEXT NOT NULL DEFAULT '',
    end_session_endpoint TEXT NOT NULL DEFAULT '',
    client_id TEXT NOT NULL DEFAULT '',
    client_secret_ref TEXT NOT NULL DEFAULT '',
    role_claim VARCHAR(128) NOT NULL DEFAULT '',
    role_mappings TEXT NOT NULL DEFAULT '{}',
    default_role VARCHAR(32) NOT NULL DEFAULT 'EMPLOYEE',
    saml_sso_url TEXT NOT NULL DEFAULT '',
    saml_entity_id TEXT NOT NULL DEFAULT '',
    saml_certificate_pem TEXT NOT NULL DEFAULT '',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    deleted BOOLEAN NOT NULL DEFAULT FALSE,
    CONSTRAINT sso_providers_protocol_check CHECK (protocol IN ('OIDC', 'SAML'))
);

CREATE UNIQUE INDEX uq_sso_providers_tenant_name
    ON sso_providers (tenant_id, LOWER(display_name))
    WHERE deleted = FALSE;
CREATE INDEX idx_sso_providers_tenant ON sso_providers (tenant_id) WHERE deleted = FALSE;

CREATE TABLE sso_identities (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL,
    provider_id UUID NOT NULL REFERENCES sso_providers (id),
    user_id UUID NOT NULL REFERENCES users (id),
    external_subject VARCHAR(512) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT uq_sso_identity_external UNIQUE (provider_id, external_subject),
    CONSTRAINT uq_sso_identity_user UNIQUE (provider_id, user_id)
);

CREATE INDEX idx_sso_identities_user ON sso_identities (tenant_id, user_id);

CREATE TABLE sso_auth_requests (
    state_hash VARCHAR(64) PRIMARY KEY,
    tenant_id UUID NOT NULL,
    provider_id UUID NOT NULL REFERENCES sso_providers (id),
    protocol VARCHAR(16) NOT NULL,
    nonce VARCHAR(255),
    code_verifier VARCHAR(255),
    request_id VARCHAR(255),
    expires_at TIMESTAMPTZ NOT NULL,
    consumed BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX idx_sso_auth_requests_expiry ON sso_auth_requests (expires_at);

CREATE TABLE sso_assertion_replays (
    assertion_id VARCHAR(512) PRIMARY KEY,
    expires_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX idx_sso_assertion_replays_expiry ON sso_assertion_replays (expires_at);

ALTER TABLE sso_providers ENABLE ROW LEVEL SECURITY;
ALTER TABLE sso_providers FORCE ROW LEVEL SECURITY;
CREATE POLICY sso_providers_isolation ON sso_providers
    USING (current_setting('awap.tenant_id', true) IS NULL
        OR tenant_id = current_setting('awap.tenant_id', true)::uuid);

ALTER TABLE sso_identities ENABLE ROW LEVEL SECURITY;
ALTER TABLE sso_identities FORCE ROW LEVEL SECURITY;
CREATE POLICY sso_identities_isolation ON sso_identities
    USING (current_setting('awap.tenant_id', true) IS NULL
        OR tenant_id = current_setting('awap.tenant_id', true)::uuid);

ALTER TABLE sso_auth_requests ENABLE ROW LEVEL SECURITY;
ALTER TABLE sso_auth_requests FORCE ROW LEVEL SECURITY;
CREATE POLICY sso_auth_requests_isolation ON sso_auth_requests
    USING (current_setting('awap.tenant_id', true) IS NULL
        OR tenant_id = current_setting('awap.tenant_id', true)::uuid);

-- The replay guard is deliberately global: an assertion id is unique across the platform so a
-- replay cannot succeed by being presented against another tenant.
ALTER TABLE sso_assertion_replays ENABLE ROW LEVEL SECURITY;
ALTER TABLE sso_assertion_replays FORCE ROW LEVEL SECURITY;
CREATE POLICY sso_assertion_replays_isolation ON sso_assertion_replays
    USING (TRUE);
