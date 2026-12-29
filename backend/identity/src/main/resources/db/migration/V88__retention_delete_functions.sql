-- Issue 654: delete and release helpers for a retention claim.
--
-- The delete re-checks the class eligibility predicate and the hold flag, so a row that gained a
-- hold or a new active reference after the claim but before the delete is left untouched.

CREATE FUNCTION awap_delete_retention_claim(
    p_class TEXT,
    p_tenant UUID,
    p_token UUID,
    p_cutoff TIMESTAMPTZ
)
RETURNS INTEGER
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public, pg_temp
AS $$
DECLARE
    removed INTEGER;
BEGIN
    IF p_class IS NULL OR p_tenant IS NULL OR p_token IS NULL OR p_cutoff IS NULL THEN
        RAISE EXCEPTION 'class, tenant, token and cutoff are required';
    END IF;
    IF p_class = 'WORKFLOW_INSTANCE' THEN
        DELETE FROM workflow_instances e
         WHERE e.tenant_id = p_tenant
           AND e.retention_claim_token = p_token
           AND e.retention_hold = FALSE
           AND e.state IN ('COMPLETED', 'FAILED', 'CANCELLED')
           AND e.updated_at < p_cutoff
           AND NOT EXISTS (
               SELECT 1 FROM tasks t
                WHERE t.tenant_id = e.tenant_id
                  AND t.workflow_instance_id = e.id
                  AND t.deleted = FALSE
                  AND t.status IN ('OPEN', 'ASSIGNED', 'IN_PROGRESS'));
        GET DIAGNOSTICS removed = ROW_COUNT;
    ELSIF p_class = 'FORM_SUBMISSION' THEN
        DELETE FROM form_submissions e
         WHERE e.tenant_id = p_tenant
           AND e.retention_claim_token = p_token
           AND e.deleted = TRUE
           AND e.retention_hold = FALSE
           AND e.created_at < p_cutoff
           AND (e.workflow_instance_id IS NULL OR NOT EXISTS (
               SELECT 1 FROM workflow_instances w
                WHERE w.tenant_id = e.tenant_id
                  AND w.id = e.workflow_instance_id
                  AND w.deleted = FALSE
                  AND w.state IN ('CREATED', 'STARTED', 'RUNNING', 'WAITING', 'PAUSED')));
        GET DIAGNOSTICS removed = ROW_COUNT;
    ELSIF p_class = 'TASK' THEN
        DELETE FROM tasks e
         WHERE e.tenant_id = p_tenant
           AND e.retention_claim_token = p_token
           AND e.status IN ('REJECTED', 'APPROVED', 'COMPLETED', 'CANCELLED')
           AND COALESCE(e.completed_at, e.updated_at) < p_cutoff
           AND e.retention_hold = FALSE;
        GET DIAGNOSTICS removed = ROW_COUNT;
    ELSIF p_class = 'TASK_COMMENT' THEN
        DELETE FROM task_comments e
         WHERE e.tenant_id = p_tenant
           AND e.retention_claim_token = p_token
           AND e.deleted = TRUE
           AND e.retention_hold = FALSE
           AND e.updated_at < p_cutoff
           AND NOT EXISTS (
               SELECT 1 FROM tasks t
                WHERE t.tenant_id = e.tenant_id
                  AND t.id = e.task_id
                  AND t.deleted = FALSE
                  AND t.status IN ('OPEN', 'ASSIGNED', 'IN_PROGRESS'));
        GET DIAGNOSTICS removed = ROW_COUNT;
    ELSIF p_class = 'ATTACHMENT' THEN
        DELETE FROM task_attachments e
         WHERE e.tenant_id = p_tenant
           AND e.retention_claim_token = p_token
           AND e.deleted = TRUE
           AND e.retention_hold = FALSE
           AND e.created_at < p_cutoff
           AND NOT EXISTS (
               SELECT 1 FROM tasks t
                WHERE t.tenant_id = e.tenant_id
                  AND t.id = e.task_id
                  AND t.deleted = FALSE
                  AND t.status IN ('OPEN', 'ASSIGNED', 'IN_PROGRESS'));
        GET DIAGNOSTICS removed = ROW_COUNT;
    ELSE
        RAISE EXCEPTION 'unknown retention class %', p_class;
    END IF;
    RETURN removed;
END;
$$;

REVOKE ALL ON FUNCTION awap_delete_retention_claim(TEXT, UUID, UUID, TIMESTAMPTZ) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION awap_delete_retention_claim(TEXT, UUID, UUID, TIMESTAMPTZ) TO awap_app;

CREATE FUNCTION awap_release_retention_claim(
    p_class TEXT,
    p_tenant UUID,
    p_token UUID
)
RETURNS INTEGER
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public, pg_temp
AS $$
DECLARE
    released INTEGER;
BEGIN
    IF p_class IS NULL OR p_tenant IS NULL OR p_token IS NULL THEN
        RAISE EXCEPTION 'class, tenant and token are required';
    END IF;
    IF p_class = 'WORKFLOW_INSTANCE' THEN
        UPDATE workflow_instances SET retention_claim_token = NULL, retention_claimed_at = NULL
         WHERE tenant_id = p_tenant AND retention_claim_token = p_token;
    ELSIF p_class = 'FORM_SUBMISSION' THEN
        UPDATE form_submissions SET retention_claim_token = NULL, retention_claimed_at = NULL
         WHERE tenant_id = p_tenant AND retention_claim_token = p_token;
    ELSIF p_class = 'TASK' THEN
        UPDATE tasks SET retention_claim_token = NULL, retention_claimed_at = NULL
         WHERE tenant_id = p_tenant AND retention_claim_token = p_token;
    ELSIF p_class = 'TASK_COMMENT' THEN
        UPDATE task_comments SET retention_claim_token = NULL, retention_claimed_at = NULL
         WHERE tenant_id = p_tenant AND retention_claim_token = p_token;
    ELSIF p_class = 'ATTACHMENT' THEN
        UPDATE task_attachments SET retention_claim_token = NULL, retention_claimed_at = NULL
         WHERE tenant_id = p_tenant AND retention_claim_token = p_token;
    ELSE
        RAISE EXCEPTION 'unknown retention class %', p_class;
    END IF;
    GET DIAGNOSTICS released = ROW_COUNT;
    RETURN released;
END;
$$;

REVOKE ALL ON FUNCTION awap_release_retention_claim(TEXT, UUID, UUID) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION awap_release_retention_claim(TEXT, UUID, UUID) TO awap_app;
