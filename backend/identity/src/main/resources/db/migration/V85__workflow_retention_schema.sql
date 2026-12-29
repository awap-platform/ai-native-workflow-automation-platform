-- Issue 654: tenant-configurable retention policy for workflow data classes.
--
-- Every workflow data table gains a legal/retention hold flag and a retention claim token so a
-- batch can be archived by the application before the same rows are deleted by token. Form
-- submissions had no soft-delete marker, so `deleted` is added there. Per-tenant overrides live in
-- `tenant_retention_policies`, which is tenant-scoped under RLS.

ALTER TABLE workflow_instances
    ADD COLUMN retention_hold BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN retention_claim_token UUID,
    ADD COLUMN retention_claimed_at TIMESTAMPTZ;

ALTER TABLE form_submissions
    ADD COLUMN deleted BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN retention_hold BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN retention_claim_token UUID,
    ADD COLUMN retention_claimed_at TIMESTAMPTZ;

ALTER TABLE tasks
    ADD COLUMN retention_hold BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN retention_claim_token UUID,
    ADD COLUMN retention_claimed_at TIMESTAMPTZ;

ALTER TABLE task_comments
    ADD COLUMN retention_hold BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN retention_claim_token UUID,
    ADD COLUMN retention_claimed_at TIMESTAMPTZ;

ALTER TABLE task_attachments
    ADD COLUMN retention_hold BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN retention_claim_token UUID,
    ADD COLUMN retention_claimed_at TIMESTAMPTZ;

CREATE INDEX IF NOT EXISTS idx_workflow_instances_retention
    ON workflow_instances (tenant_id, updated_at);
CREATE INDEX IF NOT EXISTS idx_form_submissions_retention
    ON form_submissions (tenant_id, created_at);
CREATE INDEX IF NOT EXISTS idx_tasks_retention
    ON tasks (tenant_id, updated_at);
CREATE INDEX IF NOT EXISTS idx_task_comments_retention
    ON task_comments (tenant_id, updated_at);
CREATE INDEX IF NOT EXISTS idx_task_attachments_retention
    ON task_attachments (tenant_id, created_at);

CREATE TABLE tenant_retention_policies (
    tenant_id UUID NOT NULL,
    data_class VARCHAR(32) NOT NULL,
    retention_days INTEGER NOT NULL,
    updated_by UUID NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (tenant_id, data_class),
    CONSTRAINT ck_tenant_retention_policies_class CHECK (data_class IN (
        'WORKFLOW_INSTANCE', 'EXECUTION_LOG', 'FORM_SUBMISSION',
        'TASK', 'TASK_COMMENT', 'ATTACHMENT')),
    CONSTRAINT ck_tenant_retention_policies_days CHECK
        (retention_days >= 1 AND retention_days <= 3650)
);

ALTER TABLE tenant_retention_policies ENABLE ROW LEVEL SECURITY;
ALTER TABLE tenant_retention_policies FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_retention_policies_isolation ON tenant_retention_policies
    USING (tenant_id = current_setting('awap.tenant_id', true)::uuid);
CREATE POLICY tenant_retention_policies_insert ON tenant_retention_policies FOR INSERT
    WITH CHECK (tenant_id = current_setting('awap.tenant_id', true)::uuid);
CREATE POLICY tenant_retention_policies_update ON tenant_retention_policies FOR UPDATE
    USING (tenant_id = current_setting('awap.tenant_id', true)::uuid)
    WITH CHECK (tenant_id = current_setting('awap.tenant_id', true)::uuid);
