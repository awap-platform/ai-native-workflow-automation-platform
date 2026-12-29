-- Issue 655: erasure window enforcement for backup and PITR restores.
--
-- Completed erasures are already stored append-only in erasure_evidence and tenant deletions in
-- tenant_deletion_evidence; their maximum timestamp per tenant is the minimum allowed restore
-- point. This migration adds the audited override record and its mandatory re-erasure follow-up.
-- Both tables are platform-operator bookkeeping (no tenant personal data, no tenant RLS path).

CREATE TABLE restore_override_audit (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL,
    restore_timestamp TIMESTAMPTZ NOT NULL,
    latest_erasure_at TIMESTAMPTZ NOT NULL,
    actor_id UUID NOT NULL,
    reason VARCHAR(500) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX idx_restore_override_audit_tenant
    ON restore_override_audit (tenant_id, created_at DESC);

CREATE FUNCTION restore_override_audit_append_only() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'restore override audit is append-only';
END;
$$;

CREATE TRIGGER trg_restore_override_audit_append_only
    BEFORE UPDATE OR DELETE ON restore_override_audit
    FOR EACH ROW EXECUTE FUNCTION restore_override_audit_append_only();

CREATE TABLE re_erasure_followups (
    id UUID PRIMARY KEY,
    override_id UUID NOT NULL REFERENCES restore_override_audit (id),
    tenant_id UUID NOT NULL,
    status VARCHAR(16) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    completed_at TIMESTAMPTZ,
    CONSTRAINT ck_re_erasure_followups_status CHECK (status IN ('PENDING', 'COMPLETED')),
    CONSTRAINT ck_re_erasure_followups_completed CHECK
        ((status = 'COMPLETED' AND completed_at IS NOT NULL)
        OR (status = 'PENDING' AND completed_at IS NULL))
);

CREATE INDEX idx_re_erasure_followups_tenant
    ON re_erasure_followups (tenant_id, created_at DESC);
