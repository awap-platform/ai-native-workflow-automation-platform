-- Issue 651: data subject requests (KVKK Art. 7 / GDPR Art. 17) and immutable erasure evidence.
--
-- A request is tenant-scoped and moves REQUESTED -> VERIFIED -> IN_PROGRESS -> COMPLETED, or ends
-- in PARTIAL_FAILURE when a table step failed and can be resumed. Progress is persisted per step so
-- a resumed execution never double counts. The evidence table is append-only (trigger) and keeps an
-- opaque subject reference plus per-table counts, never the erased values.

CREATE TABLE data_subject_requests (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL,
    subject_id UUID NOT NULL,
    request_type VARCHAR(16) NOT NULL,
    status VARCHAR(20) NOT NULL,
    requested_by UUID NOT NULL,
    requested_at TIMESTAMPTZ NOT NULL,
    verified_by UUID,
    verified_at TIMESTAMPTZ,
    completed_at TIMESTAMPTZ,
    failure_reason VARCHAR(500),
    CONSTRAINT ck_data_subject_requests_type CHECK (request_type IN ('ERASURE', 'ACCESS')),
    CONSTRAINT ck_data_subject_requests_status CHECK (status IN
        ('REQUESTED', 'VERIFIED', 'IN_PROGRESS', 'COMPLETED', 'PARTIAL_FAILURE')),
    CONSTRAINT ck_data_subject_requests_verified CHECK
        (status = 'REQUESTED' OR (verified_by IS NOT NULL AND verified_at IS NOT NULL))
);

CREATE INDEX idx_data_subject_requests_tenant_requested
    ON data_subject_requests (tenant_id, requested_at DESC, id DESC);

ALTER TABLE data_subject_requests ENABLE ROW LEVEL SECURITY;
ALTER TABLE data_subject_requests FORCE ROW LEVEL SECURITY;
CREATE POLICY data_subject_requests_isolation ON data_subject_requests
    USING (tenant_id = current_setting('awap.tenant_id', true)::uuid);
CREATE POLICY data_subject_requests_insert ON data_subject_requests FOR INSERT
    WITH CHECK (tenant_id = current_setting('awap.tenant_id', true)::uuid);
CREATE POLICY data_subject_requests_update ON data_subject_requests FOR UPDATE
    USING (tenant_id = current_setting('awap.tenant_id', true)::uuid)
    WITH CHECK (tenant_id = current_setting('awap.tenant_id', true)::uuid);

CREATE TABLE data_subject_request_steps (
    request_id UUID NOT NULL REFERENCES data_subject_requests (id),
    tenant_id UUID NOT NULL,
    step_name VARCHAR(40) NOT NULL,
    rows_affected INTEGER NOT NULL,
    completed_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (request_id, step_name)
);

ALTER TABLE data_subject_request_steps ENABLE ROW LEVEL SECURITY;
ALTER TABLE data_subject_request_steps FORCE ROW LEVEL SECURITY;
CREATE POLICY data_subject_request_steps_isolation ON data_subject_request_steps
    USING (tenant_id = current_setting('awap.tenant_id', true)::uuid);
CREATE POLICY data_subject_request_steps_insert ON data_subject_request_steps FOR INSERT
    WITH CHECK (tenant_id = current_setting('awap.tenant_id', true)::uuid);

CREATE TABLE erasure_evidence (
    id UUID PRIMARY KEY,
    request_id UUID NOT NULL,
    tenant_id UUID NOT NULL,
    subject_reference VARCHAR(64) NOT NULL,
    erased_at TIMESTAMPTZ NOT NULL,
    actor_id UUID NOT NULL,
    table_counts JSONB NOT NULL,
    total_rows INTEGER NOT NULL,
    CONSTRAINT uq_erasure_evidence_request UNIQUE (request_id),
    CONSTRAINT ck_erasure_evidence_total CHECK (total_rows >= 0)
);

ALTER TABLE erasure_evidence ENABLE ROW LEVEL SECURITY;
ALTER TABLE erasure_evidence FORCE ROW LEVEL SECURITY;
CREATE POLICY erasure_evidence_isolation ON erasure_evidence
    USING (tenant_id = current_setting('awap.tenant_id', true)::uuid);
CREATE POLICY erasure_evidence_insert ON erasure_evidence FOR INSERT
    WITH CHECK (tenant_id = current_setting('awap.tenant_id', true)::uuid);

CREATE FUNCTION erasure_evidence_append_only() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'erasure evidence is append-only';
END;
$$;

CREATE TRIGGER trg_erasure_evidence_append_only
    BEFORE UPDATE OR DELETE ON erasure_evidence
    FOR EACH ROW EXECUTE FUNCTION erasure_evidence_append_only();

-- The audit trail stays append-only. Subject erasure is the single permitted redaction: it runs
-- through this definer function, which removes the actor and the free-form values of the subject's
-- rows while the action, entity and timestamp remain for the legal retention obligation. The
-- function is owned by the migration role and pins the search path, so the application role cannot
-- write audit rows itself (it holds no UPDATE policy on the table).
CREATE FUNCTION awap_redact_subject_audit(p_tenant UUID, p_subject UUID)
RETURNS integer
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public, pg_temp
AS $$
DECLARE
    affected integer;
BEGIN
    UPDATE organization_audit_events
       SET actor_id = NULL, old_value = NULL, new_value = NULL
     WHERE tenant_id = p_tenant
       AND (actor_id = p_subject OR (entity_type = 'USER' AND entity_id = p_subject))
       AND (actor_id IS NOT NULL OR old_value IS NOT NULL OR new_value IS NOT NULL);
    GET DIAGNOSTICS affected = ROW_COUNT;
    RETURN affected;
END;
$$;

REVOKE ALL ON FUNCTION awap_redact_subject_audit(UUID, UUID) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION awap_redact_subject_audit(UUID, UUID) TO awap_app;
