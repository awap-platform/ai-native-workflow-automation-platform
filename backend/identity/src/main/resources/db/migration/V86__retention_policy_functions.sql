-- Issue 654: tenant retention policy lookups and dry-run eligible counts.
--
-- The definer helpers let the scheduler read one tenant's overrides without a request context,
-- while the API path reads and writes the table under the tenant RLS setting. The count helper
-- uses the exact same eligibility predicate as the claim function so a dry run matches the rows a
-- purge would delete.

CREATE FUNCTION awap_tenant_retention_days(p_tenant UUID, p_class TEXT)
RETURNS INTEGER
LANGUAGE sql
SECURITY DEFINER
SET search_path = public, pg_temp
AS $$
  SELECT p.retention_days
    FROM tenant_retention_policies p
   WHERE p.tenant_id = p_tenant
     AND p.data_class = p_class
$$;

REVOKE ALL ON FUNCTION awap_tenant_retention_days(UUID, TEXT) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION awap_tenant_retention_days(UUID, TEXT) TO awap_app;

CREATE FUNCTION awap_list_tenant_retention_policies(p_tenant UUID)
RETURNS TABLE(data_class VARCHAR(32), retention_days INTEGER)
LANGUAGE sql
SECURITY DEFINER
SET search_path = public, pg_temp
AS $$
  SELECT p.data_class, p.retention_days
    FROM tenant_retention_policies p
   WHERE p.tenant_id = p_tenant
   ORDER BY p.data_class
$$;

REVOKE ALL ON FUNCTION awap_list_tenant_retention_policies(UUID) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION awap_list_tenant_retention_policies(UUID) TO awap_app;

CREATE FUNCTION awap_count_retention_eligible(
    p_class TEXT,
    p_tenant UUID,
    p_cutoff TIMESTAMPTZ
)
RETURNS INTEGER
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public, pg_temp
AS $$
DECLARE
    total INTEGER;
BEGIN
    IF p_class IS NULL OR p_tenant IS NULL OR p_cutoff IS NULL THEN
        RAISE EXCEPTION 'class, tenant and cutoff are required';
    END IF;
    IF p_class = 'WORKFLOW_INSTANCE' THEN
        SELECT count(*) INTO total
          FROM workflow_instances w
         WHERE w.tenant_id = p_tenant
           AND w.state IN ('COMPLETED', 'FAILED', 'CANCELLED')
           AND w.updated_at < p_cutoff
           AND w.retention_hold = FALSE
           AND NOT EXISTS (
               SELECT 1 FROM tasks t
                WHERE t.tenant_id = w.tenant_id
                  AND t.workflow_instance_id = w.id
                  AND t.deleted = FALSE
                  AND t.status IN ('OPEN', 'ASSIGNED', 'IN_PROGRESS'));
    ELSIF p_class = 'FORM_SUBMISSION' THEN
        SELECT count(*) INTO total
          FROM form_submissions s
         WHERE s.tenant_id = p_tenant
           AND s.deleted = TRUE
           AND s.created_at < p_cutoff
           AND s.retention_hold = FALSE
           AND (s.workflow_instance_id IS NULL OR NOT EXISTS (
               SELECT 1 FROM workflow_instances w
                WHERE w.tenant_id = s.tenant_id
                  AND w.id = s.workflow_instance_id
                  AND w.deleted = FALSE
                  AND w.state IN ('CREATED', 'STARTED', 'RUNNING', 'WAITING', 'PAUSED')));
    ELSIF p_class = 'TASK' THEN
        SELECT count(*) INTO total
          FROM tasks t
         WHERE t.tenant_id = p_tenant
           AND t.status IN ('REJECTED', 'APPROVED', 'COMPLETED', 'CANCELLED')
           AND COALESCE(t.completed_at, t.updated_at) < p_cutoff
           AND t.retention_hold = FALSE;
    ELSIF p_class = 'TASK_COMMENT' THEN
        SELECT count(*) INTO total
          FROM task_comments c
         WHERE c.tenant_id = p_tenant
           AND c.deleted = TRUE
           AND c.updated_at < p_cutoff
           AND c.retention_hold = FALSE
           AND NOT EXISTS (
               SELECT 1 FROM tasks t
                WHERE t.tenant_id = c.tenant_id
                  AND t.id = c.task_id
                  AND t.deleted = FALSE
                  AND t.status IN ('OPEN', 'ASSIGNED', 'IN_PROGRESS'));
    ELSIF p_class = 'ATTACHMENT' THEN
        SELECT count(*) INTO total
          FROM task_attachments a
         WHERE a.tenant_id = p_tenant
           AND a.deleted = TRUE
           AND a.created_at < p_cutoff
           AND a.retention_hold = FALSE
           AND NOT EXISTS (
               SELECT 1 FROM tasks t
                WHERE t.tenant_id = a.tenant_id
                  AND t.id = a.task_id
                  AND t.deleted = FALSE
                  AND t.status IN ('OPEN', 'ASSIGNED', 'IN_PROGRESS'));
    ELSIF p_class = 'EXECUTION_LOG' THEN
        SELECT count(*) INTO total
          FROM execution_logs l
         WHERE l.tenant_id = p_tenant
           AND l.created_at < p_cutoff
           AND l.legal_hold = FALSE;
    ELSE
        RAISE EXCEPTION 'unknown retention class %', p_class;
    END IF;
    RETURN total;
END;
$$;

REVOKE ALL ON FUNCTION awap_count_retention_eligible(TEXT, UUID, TIMESTAMPTZ) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION awap_count_retention_eligible(TEXT, UUID, TIMESTAMPTZ) TO awap_app;
