-- Issue 625: durable task-level SLA metadata. The deadline keeps living in the existing
-- tasks.escalate_at column; sla_source records where the deadline came from and sla_target_minutes
-- the configured target so DTOs and reports can show it without recomputing.

ALTER TABLE tasks ADD COLUMN sla_source VARCHAR(16);
ALTER TABLE tasks ADD COLUMN sla_target_minutes INTEGER;

ALTER TABLE tasks
    ADD CONSTRAINT tasks_sla_source_check
    CHECK (sla_source IS NULL OR sla_source IN ('APPROVAL', 'TASK', 'MANUAL'));

ALTER TABLE tasks
    ADD CONSTRAINT tasks_sla_target_minutes_range
    CHECK (
        sla_target_minutes IS NULL
        OR (sla_target_minutes >= 1 AND sla_target_minutes <= 10080)
    );

-- Reporting by source (the deadline lookup already uses idx_tasks_escalation_pending from V55).
CREATE INDEX idx_tasks_sla_source
    ON tasks (tenant_id, sla_source)
    WHERE sla_source IS NOT NULL AND deleted = FALSE;
