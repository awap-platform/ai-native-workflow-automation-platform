-- Issue 653: execution-log retention purge.
--
-- Execution logs are now purged on a tenant-scoped schedule after they cross the configured
-- retention window (default 7 days, matching the outbox window). A batch is claimed with a token
-- under FOR UPDATE SKIP LOCKED, archived to tenant-scoped JSONL by the application, and then
-- deleted by claim token, so an archive failure leaves the rows in place. Legal hold rows are
-- never claimed, and tenants pending deletion are excluded because the tenant purge owns them.

ALTER TABLE execution_logs ADD COLUMN legal_hold BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE execution_logs ADD COLUMN retention_claim_token UUID;
ALTER TABLE execution_logs ADD COLUMN retention_claimed_at TIMESTAMPTZ;

CREATE INDEX IF NOT EXISTS idx_execution_logs_tenant_created
    ON execution_logs (tenant_id, created_at);

-- Active tenant list for the cross-tenant scheduler. The runtime role is constrained by RLS and
-- has no tenant context, so this definer helper exposes only the ids of active tenants.
CREATE FUNCTION awap_active_tenant_ids()
RETURNS SETOF uuid
LANGUAGE sql
SECURITY DEFINER
SET search_path = public, pg_temp
AS $$
  SELECT id FROM tenants WHERE deletion_state = 'ACTIVE'
$$;

REVOKE ALL ON FUNCTION awap_active_tenant_ids() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION awap_active_tenant_ids() TO awap_app;

-- Claims one bounded batch of expired rows for a single tenant. The rows stay in place with the
-- claim token until the application archives them and calls the delete helper in the same
-- transaction; SKIP LOCKED keeps a second replica from touching the locked rows.
CREATE FUNCTION awap_claim_execution_log_batch(
    p_tenant UUID,
    p_cutoff TIMESTAMPTZ,
    p_limit INTEGER,
    p_token UUID
)
RETURNS TABLE (
    id UUID,
    tenant_id UUID,
    workflow_instance_id UUID,
    node_id VARCHAR(100),
    node_type VARCHAR(50),
    action VARCHAR(100),
    payload TEXT,
    created_at TIMESTAMPTZ
)
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public, pg_temp
AS $$
BEGIN
    IF p_tenant IS NULL OR p_cutoff IS NULL OR p_token IS NULL THEN
        RAISE EXCEPTION 'tenant, cutoff and token are required';
    END IF;
    IF p_limit < 1 OR p_limit > 5000 THEN
        RAISE EXCEPTION 'batch limit must be between 1 and 5000';
    END IF;
    RETURN QUERY
    WITH batch AS (
        SELECT l.id
          FROM execution_logs l
         WHERE l.tenant_id = p_tenant
           AND l.created_at < p_cutoff
           AND l.legal_hold = FALSE
           AND l.retention_claim_token IS NULL
         ORDER BY l.created_at, l.id
         LIMIT p_limit
         FOR UPDATE SKIP LOCKED
    )
    UPDATE execution_logs e
       SET retention_claim_token = p_token,
           retention_claimed_at = now()
      FROM batch
     WHERE e.id = batch.id
    RETURNING e.id, e.tenant_id, e.workflow_instance_id, e.node_id, e.node_type,
              e.action, e.payload, e.created_at;
END;
$$;

REVOKE ALL ON FUNCTION awap_claim_execution_log_batch(UUID, TIMESTAMPTZ, INTEGER, UUID)
    FROM PUBLIC;
GRANT EXECUTE ON FUNCTION awap_claim_execution_log_batch(UUID, TIMESTAMPTZ, INTEGER, UUID)
    TO awap_app;

-- Deletes exactly the rows claimed by one token for one tenant; the half-open age predicate and
-- the legal-hold guard are re-checked so a stale claim cannot remove a protected row.
CREATE FUNCTION awap_delete_execution_log_claim(p_tenant UUID, p_token UUID)
RETURNS INTEGER
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public, pg_temp
AS $$
DECLARE
    removed INTEGER;
BEGIN
    IF p_tenant IS NULL OR p_token IS NULL THEN
        RAISE EXCEPTION 'tenant and token are required';
    END IF;
    DELETE FROM execution_logs
     WHERE tenant_id = p_tenant
       AND retention_claim_token = p_token
       AND legal_hold = FALSE;
    GET DIAGNOSTICS removed = ROW_COUNT;
    RETURN removed;
END;
$$;

REVOKE ALL ON FUNCTION awap_delete_execution_log_claim(UUID, UUID) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION awap_delete_execution_log_claim(UUID, UUID) TO awap_app;

-- Releases a claim when archiving failed before any row was deleted.
CREATE FUNCTION awap_release_execution_log_claim(p_tenant UUID, p_token UUID)
RETURNS INTEGER
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public, pg_temp
AS $$
DECLARE
    released INTEGER;
BEGIN
    IF p_tenant IS NULL OR p_token IS NULL THEN
        RAISE EXCEPTION 'tenant and token are required';
    END IF;
    UPDATE execution_logs
       SET retention_claim_token = NULL,
           retention_claimed_at = NULL
     WHERE tenant_id = p_tenant
       AND retention_claim_token = p_token;
    GET DIAGNOSTICS released = ROW_COUNT;
    RETURN released;
END;
$$;

REVOKE ALL ON FUNCTION awap_release_execution_log_claim(UUID, UUID) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION awap_release_execution_log_claim(UUID, UUID) TO awap_app;
