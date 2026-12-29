-- Issue 654: bounded batch claim for workflow data retention.
--
-- One call locks and claims up to p_limit eligible rows for one tenant and one class using
-- FOR UPDATE SKIP LOCKED. The returned row_json is the archived copy; the claim token lets the
-- delete helper remove exactly these rows after the archive write succeeded.

CREATE FUNCTION awap_claim_retention_batch(
    p_class TEXT,
    p_tenant UUID,
    p_cutoff TIMESTAMPTZ,
    p_limit INTEGER,
    p_token UUID
)
RETURNS TABLE (id UUID, row_json JSONB, eligible_at TIMESTAMPTZ)
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public, pg_temp
AS $$
BEGIN
    IF p_class IS NULL OR p_tenant IS NULL OR p_cutoff IS NULL OR p_token IS NULL THEN
        RAISE EXCEPTION 'class, tenant, cutoff and token are required';
    END IF;
    IF p_limit < 1 OR p_limit > 5000 THEN
        RAISE EXCEPTION 'batch limit must be between 1 and 5000';
    END IF;
    IF p_class = 'WORKFLOW_INSTANCE' THEN
        RETURN QUERY
        WITH batch AS (
            SELECT w.id FROM workflow_instances w
             WHERE w.tenant_id = p_tenant
               AND w.state IN ('COMPLETED', 'FAILED', 'CANCELLED')
               AND w.updated_at < p_cutoff
               AND w.retention_hold = FALSE
               AND w.retention_claim_token IS NULL
               AND NOT EXISTS (
                   SELECT 1 FROM tasks t
                    WHERE t.tenant_id = w.tenant_id
                      AND t.workflow_instance_id = w.id
                      AND t.deleted = FALSE
                      AND t.status IN ('OPEN', 'ASSIGNED', 'IN_PROGRESS'))
             ORDER BY w.updated_at, w.id
             LIMIT p_limit
             FOR UPDATE SKIP LOCKED
        )
        UPDATE workflow_instances e
           SET retention_claim_token = p_token, retention_claimed_at = now()
          FROM batch
         WHERE e.id = batch.id
        RETURNING e.id, to_jsonb(e), e.updated_at;
    ELSIF p_class = 'FORM_SUBMISSION' THEN
        RETURN QUERY
        WITH batch AS (
            SELECT s.id FROM form_submissions s
             WHERE s.tenant_id = p_tenant
               AND s.deleted = TRUE
               AND s.created_at < p_cutoff
               AND s.retention_hold = FALSE
               AND s.retention_claim_token IS NULL
               AND (s.workflow_instance_id IS NULL OR NOT EXISTS (
                   SELECT 1 FROM workflow_instances w
                    WHERE w.tenant_id = s.tenant_id
                      AND w.id = s.workflow_instance_id
                      AND w.deleted = FALSE
                      AND w.state IN ('CREATED', 'STARTED', 'RUNNING', 'WAITING', 'PAUSED')))
             ORDER BY s.created_at, s.id
             LIMIT p_limit
             FOR UPDATE SKIP LOCKED
        )
        UPDATE form_submissions e
           SET retention_claim_token = p_token, retention_claimed_at = now()
          FROM batch
         WHERE e.id = batch.id
        RETURNING e.id, to_jsonb(e), e.created_at;
    ELSIF p_class = 'TASK' THEN
        RETURN QUERY
        WITH batch AS (
            SELECT t.id FROM tasks t
             WHERE t.tenant_id = p_tenant
               AND t.status IN ('REJECTED', 'APPROVED', 'COMPLETED', 'CANCELLED')
               AND COALESCE(t.completed_at, t.updated_at) < p_cutoff
               AND t.retention_hold = FALSE
               AND t.retention_claim_token IS NULL
             ORDER BY COALESCE(t.completed_at, t.updated_at), t.id
             LIMIT p_limit
             FOR UPDATE SKIP LOCKED
        )
        UPDATE tasks e
           SET retention_claim_token = p_token, retention_claimed_at = now()
          FROM batch
         WHERE e.id = batch.id
        RETURNING e.id, to_jsonb(e), COALESCE(e.completed_at, e.updated_at);
    ELSIF p_class = 'TASK_COMMENT' THEN
        RETURN QUERY
        WITH batch AS (
            SELECT c.id FROM task_comments c
             WHERE c.tenant_id = p_tenant
               AND c.deleted = TRUE
               AND c.updated_at < p_cutoff
               AND c.retention_hold = FALSE
               AND c.retention_claim_token IS NULL
               AND NOT EXISTS (
                   SELECT 1 FROM tasks t
                    WHERE t.tenant_id = c.tenant_id
                      AND t.id = c.task_id
                      AND t.deleted = FALSE
                      AND t.status IN ('OPEN', 'ASSIGNED', 'IN_PROGRESS'))
             ORDER BY c.updated_at, c.id
             LIMIT p_limit
             FOR UPDATE SKIP LOCKED
        )
        UPDATE task_comments e
           SET retention_claim_token = p_token, retention_claimed_at = now()
          FROM batch
         WHERE e.id = batch.id
        RETURNING e.id, to_jsonb(e), e.updated_at;
    ELSIF p_class = 'ATTACHMENT' THEN
        RETURN QUERY
        WITH batch AS (
            SELECT a.id FROM task_attachments a
             WHERE a.tenant_id = p_tenant
               AND a.deleted = TRUE
               AND a.created_at < p_cutoff
               AND a.retention_hold = FALSE
               AND a.retention_claim_token IS NULL
               AND NOT EXISTS (
                   SELECT 1 FROM tasks t
                    WHERE t.tenant_id = a.tenant_id
                      AND t.id = a.task_id
                      AND t.deleted = FALSE
                      AND t.status IN ('OPEN', 'ASSIGNED', 'IN_PROGRESS'))
             ORDER BY a.created_at, a.id
             LIMIT p_limit
             FOR UPDATE SKIP LOCKED
        )
        UPDATE task_attachments e
           SET retention_claim_token = p_token, retention_claimed_at = now()
          FROM batch
         WHERE e.id = batch.id
        RETURNING e.id, to_jsonb(e), e.created_at;
    ELSE
        RAISE EXCEPTION 'unknown retention class %', p_class;
    END IF;
END;
$$;

REVOKE ALL ON FUNCTION awap_claim_retention_batch(TEXT, UUID, TIMESTAMPTZ, INTEGER, UUID)
    FROM PUBLIC;
GRANT EXECUTE ON FUNCTION awap_claim_retention_batch(TEXT, UUID, TIMESTAMPTZ, INTEGER, UUID)
    TO awap_app;
