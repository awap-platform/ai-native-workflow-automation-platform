-- Issue 652: tenant lifecycle and hard deletion (KVKK Art. 7 / GDPR Art. 17, DPA 30 day deletion).
--
-- A platform admin asks for deletion, which flips the tenant to PENDING_DELETION immediately (the
-- login path refuses it from that moment) and opens a cooling-off window with a one-time
-- confirmation token. Confirmation moves the request to READY and the worker purges the tenant
-- table by table in dependency order, deletes every object version in the tenant buckets,
-- revokes the sessions and finally keeps one anonymised tenant row plus one immutable evidence row.
--
-- The deletion bookkeeping tables are platform-operator data: they carry a tenant id for scoping
-- but no personal data (token digest, counts, reasons), and only the SYSTEM_ADMIN endpoint or the
-- scheduled worker writes them. They are deliberately not under tenant RLS like the tenant data.

ALTER TABLE tenants ADD COLUMN deletion_state VARCHAR(20) NOT NULL DEFAULT 'ACTIVE';
ALTER TABLE tenants ADD CONSTRAINT ck_tenants_deletion_state
    CHECK (deletion_state IN ('ACTIVE', 'PENDING_DELETION', 'DELETED'));
ALTER TABLE tenants ADD COLUMN deletion_requested_at TIMESTAMPTZ;
ALTER TABLE tenants ADD COLUMN deletion_execute_after TIMESTAMPTZ;
ALTER TABLE tenants ADD COLUMN deleted_at TIMESTAMPTZ;

CREATE TABLE tenant_deletion_requests (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL,
    requested_by UUID NOT NULL,
    requested_at TIMESTAMPTZ NOT NULL,
    token_digest VARCHAR(64) NOT NULL,
    execute_after TIMESTAMPTZ NOT NULL,
    status VARCHAR(16) NOT NULL,
    failure_reason VARCHAR(500),
    completed_at TIMESTAMPTZ,
    CONSTRAINT ck_tenant_deletion_requests_status CHECK (status IN
        ('PENDING', 'READY', 'IN_PROGRESS', 'COMPLETED', 'FAILED')),
    CONSTRAINT ck_tenant_deletion_requests_completed CHECK
        (status <> 'COMPLETED' OR completed_at IS NOT NULL)
);

CREATE INDEX idx_tenant_deletion_requests_tenant
    ON tenant_deletion_requests (tenant_id, requested_at DESC);

CREATE TABLE tenant_purge_steps (
    request_id UUID NOT NULL REFERENCES tenant_deletion_requests (id),
    tenant_id UUID NOT NULL,
    step_name VARCHAR(80) NOT NULL,
    rows_affected INTEGER NOT NULL,
    detail JSONB NOT NULL DEFAULT '{}'::jsonb,
    completed_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (request_id, step_name)
);

CREATE TABLE tenant_deletion_evidence (
    id UUID PRIMARY KEY,
    request_id UUID NOT NULL,
    tenant_id UUID NOT NULL,
    deleted_at TIMESTAMPTZ NOT NULL,
    actor_id UUID NOT NULL,
    table_counts JSONB NOT NULL,
    object_counts JSONB NOT NULL,
    total_rows INTEGER NOT NULL,
    total_objects INTEGER NOT NULL,
    CONSTRAINT uq_tenant_deletion_evidence_request UNIQUE (request_id)
);

CREATE FUNCTION tenant_deletion_evidence_append_only() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'tenant deletion evidence is append-only';
END;
$$;

CREATE TRIGGER trg_tenant_deletion_evidence_append_only
    BEFORE UPDATE OR DELETE ON tenant_deletion_evidence
    FOR EACH ROW EXECUTE FUNCTION tenant_deletion_evidence_append_only();

-- The incident timeline keeps rejecting updates and ordinary deletes; a tenant purge is the one
-- supervised delete, allowed only while the purge function below has set its transaction-local
-- flag (the application role holds no DELETE policy on the table and cannot set it for itself to
-- any effect without the definer function).
CREATE OR REPLACE FUNCTION incident_events_append_only() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' AND current_setting('awap.tenant_purge', true) = 'on' THEN
        RETURN OLD;
    END IF;
    RAISE EXCEPTION 'incident timeline is append-only';
END;
$$;

-- Purges one tenant-scoped table for a tenant that is already pending deletion or deleted. Owned by
-- the migration role so it bypasses the per-table privileges and the append-only audit retention
-- the application role holds; the tenant-state guard keeps it unusable for an active tenant.
CREATE FUNCTION awap_purge_tenant_table(p_tenant UUID, p_table TEXT)
RETURNS integer
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public, pg_temp
AS $$
DECLARE
    removed integer;
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM public.tenants
         WHERE id = p_tenant AND deletion_state IN ('PENDING_DELETION', 'DELETED')
    ) THEN
        RAISE EXCEPTION 'tenant % is not pending deletion', p_tenant;
    END IF;
    IF p_table !~ '^[a-z_][a-z0-9_]*$' OR NOT EXISTS (
        SELECT 1 FROM information_schema.columns
         WHERE table_schema = 'public' AND table_name = p_table AND column_name = 'tenant_id'
    ) THEN
        RAISE EXCEPTION 'table % has no tenant_id column', p_table;
    END IF;
    PERFORM set_config('awap.tenant_purge', 'on', true);
    EXECUTE format('DELETE FROM public.%I WHERE tenant_id = $1', p_table) USING p_tenant;
    GET DIAGNOSTICS removed = ROW_COUNT;
    PERFORM set_config('awap.tenant_purge', 'off', true);
    RETURN removed;
END;
$$;

REVOKE ALL ON FUNCTION awap_purge_tenant_table(UUID, TEXT) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION awap_purge_tenant_table(UUID, TEXT) TO awap_app;

-- Keeps the minimum anonymised tenant record for legal and billing obligations: the row id, the
-- plan and the timestamps stay, the slug and name are replaced and the access flags are closed.
CREATE FUNCTION awap_anonymise_deleted_tenant(p_tenant UUID)
RETURNS integer
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public, pg_temp
AS $$
DECLARE
    changed integer;
BEGIN
    UPDATE public.tenants
       SET slug = 'deleted-' || id::text,
           name = 'Deleted tenant',
           active = FALSE,
           deleted = TRUE,
           deletion_state = 'DELETED',
           deleted_at = now(),
           updated_at = now()
     WHERE id = p_tenant
       AND deletion_state IN ('PENDING_DELETION', 'DELETED');
    GET DIAGNOSTICS changed = ROW_COUNT;
    RETURN changed;
END;
$$;

REVOKE ALL ON FUNCTION awap_anonymise_deleted_tenant(UUID) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION awap_anonymise_deleted_tenant(UUID) TO awap_app;
