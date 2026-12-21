-- Issue 627: durable SLA breach records and automated breach reporting.
--
-- One row per missed task or process deadline. The unique (tenant_id, breach_key) constraint is
-- the durable breach marker: breach_key carries the scope, the subject id and the deadline epoch
-- millis, so a retried tick, a second scheduler instance or a re-detected deadline cannot insert
-- a second row or publish a second SLA_BREACHED event.

CREATE TABLE sla_breaches (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL,
    breach_key VARCHAR(200) NOT NULL,
    scope VARCHAR(16) NOT NULL,
    subject_id UUID NOT NULL,
    task_id UUID,
    workflow_instance_id UUID,
    source VARCHAR(32) NOT NULL,
    severity VARCHAR(16) NOT NULL,
    target_seconds BIGINT,
    deadline_at TIMESTAMPTZ NOT NULL,
    detected_at TIMESTAMPTZ NOT NULL,
    overdue_ms BIGINT NOT NULL,
    CONSTRAINT uq_sla_breaches_key UNIQUE (tenant_id, breach_key),
    CONSTRAINT ck_sla_breaches_scope CHECK (scope IN ('TASK', 'PROCESS')),
    CONSTRAINT ck_sla_breaches_severity CHECK (severity IN ('LOW', 'MEDIUM', 'HIGH', 'CRITICAL')),
    CONSTRAINT ck_sla_breaches_overdue CHECK (overdue_ms >= 0)
);

CREATE INDEX idx_sla_breaches_tenant_detected
    ON sla_breaches (tenant_id, detected_at, id);

ALTER TABLE sla_breaches ENABLE ROW LEVEL SECURITY;
ALTER TABLE sla_breaches FORCE ROW LEVEL SECURITY;
CREATE POLICY sla_breaches_isolation ON sla_breaches
    USING (tenant_id = current_setting('awap.tenant_id', true)::uuid);
CREATE POLICY sla_breaches_insert ON sla_breaches FOR INSERT
    WITH CHECK (tenant_id = current_setting('awap.tenant_id', true)::uuid);
