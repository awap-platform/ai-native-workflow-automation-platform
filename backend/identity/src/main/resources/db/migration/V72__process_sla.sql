-- Issue 624: optional process-level SLA policy on workflow versions and the deadline snapshot
-- computed at instance start. Existing rows keep NULL columns (no SLA).

ALTER TABLE workflow_versions ADD COLUMN process_sla_target_seconds BIGINT;
ALTER TABLE workflow_versions ADD COLUMN process_sla_warning_offsets TEXT;

ALTER TABLE workflow_instances ADD COLUMN sla_deadline_at TIMESTAMPTZ;
ALTER TABLE workflow_instances ADD COLUMN sla_target_seconds BIGINT;
ALTER TABLE workflow_instances ADD COLUMN sla_warning_offsets TEXT;
ALTER TABLE workflow_instances ADD COLUMN sla_paused_at TIMESTAMPTZ;

ALTER TABLE workflow_instances
    ADD CONSTRAINT workflow_instances_sla_target_range
    CHECK (sla_target_seconds IS NULL OR (sla_target_seconds >= 60 AND sla_target_seconds <= 604800));

CREATE INDEX idx_workflow_instances_sla_deadline
    ON workflow_instances (tenant_id, sla_deadline_at)
    WHERE sla_deadline_at IS NOT NULL AND deleted = FALSE;
