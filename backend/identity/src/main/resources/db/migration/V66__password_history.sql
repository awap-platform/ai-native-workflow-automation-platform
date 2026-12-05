-- Issue #422: password history so a password cannot be reused immediately.
-- Only hashes are stored; the clear-text value never reaches the database.
-- Tenant-scoped with the same RLS contract as users (V7) and pruned to the last N rows per user.

CREATE TABLE password_history (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL,
    user_id UUID NOT NULL,
    password_hash VARCHAR(255) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX idx_password_history_user
    ON password_history(tenant_id, user_id, created_at DESC);

ALTER TABLE password_history ENABLE ROW LEVEL SECURITY;
ALTER TABLE password_history FORCE ROW LEVEL SECURITY;

CREATE POLICY password_history_isolation ON password_history
    USING (current_setting('awap.tenant_id', true) IS NULL
        OR tenant_id = current_setting('awap.tenant_id', true)::uuid);

-- The transparent re-encode on login happens before a tenant context exists, and RLS would hide
-- the row. The write therefore goes through the same SECURITY DEFINER pattern as the lockout
-- helpers (V21), scoped to one user id and never deleting anything.
CREATE FUNCTION awap_update_password_hash(p_user UUID, p_password_hash VARCHAR)
RETURNS void
LANGUAGE sql
SECURITY DEFINER
SET search_path = public
AS $$
  UPDATE users SET password_hash = p_password_hash, updated_at = now()
  WHERE id = p_user AND deleted = false
$$;

GRANT EXECUTE ON FUNCTION awap_update_password_hash(UUID, VARCHAR) TO awap_app;
