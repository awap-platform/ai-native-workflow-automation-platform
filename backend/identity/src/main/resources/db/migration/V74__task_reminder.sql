-- Issue 626: automatic task SLA reminders.
--
-- tasks keeps the configured reminder offsets (ascending minutes, CSV) and the next unsent
-- reminder instant in UTC. task_reminder_sends is the durable per-(task, offset) marker: the
-- unique constraint makes a duplicate tick or a crashed scheduler unable to send twice.

ALTER TABLE tasks ADD COLUMN sla_reminder_offsets_minutes TEXT;
ALTER TABLE tasks ADD COLUMN sla_reminder_due_at TIMESTAMPTZ;

CREATE INDEX idx_tasks_reminder_due
    ON tasks (tenant_id, sla_reminder_due_at)
    WHERE sla_reminder_due_at IS NOT NULL AND deleted = FALSE;

CREATE TABLE task_reminder_sends (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL,
    task_id UUID NOT NULL,
    offset_minutes INTEGER NOT NULL,
    sent_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT uq_task_reminder_sends UNIQUE (task_id, offset_minutes),
    CONSTRAINT task_reminder_sends_offset_positive CHECK (offset_minutes >= 1)
);

CREATE INDEX idx_task_reminder_sends_task
    ON task_reminder_sends (task_id);

ALTER TABLE task_reminder_sends ENABLE ROW LEVEL SECURITY;
ALTER TABLE task_reminder_sends FORCE ROW LEVEL SECURITY;
CREATE POLICY task_reminder_sends_isolation ON task_reminder_sends
    USING (tenant_id = current_setting('awap.tenant_id', true)::uuid);
CREATE POLICY task_reminder_sends_insert ON task_reminder_sends FOR INSERT
    WITH CHECK (tenant_id = current_setting('awap.tenant_id', true)::uuid);
CREATE POLICY task_reminder_sends_update ON task_reminder_sends FOR UPDATE
    USING (tenant_id = current_setting('awap.tenant_id', true)::uuid)
    WITH CHECK (tenant_id = current_setting('awap.tenant_id', true)::uuid);
CREATE POLICY task_reminder_sends_delete ON task_reminder_sends FOR DELETE
    USING (tenant_id = current_setting('awap.tenant_id', true)::uuid);

-- Built-in reminder template for existing tenants; new tenants fall back to the code template in
-- NotificationTemplateRenderer. Placeholders: {{title}}, {{deadlineAt}}, {{link}}.
INSERT INTO notification_templates
    (id, tenant_id, template_key, locale, subject, body, version, active, created_at, updated_at)
SELECT gen_random_uuid(), t.id, seed.template_key, seed.locale, seed.subject, seed.body,
       0, TRUE, now(), now()
FROM tenants t
CROSS JOIN (VALUES
    ('task-reminder', 'en', 'Task deadline approaching',
     'Reminder: task {{title}} is due at {{deadlineAt}}. Open: {{link}}'),
    ('task-reminder', 'tr', 'Görev süresi yaklaşıyor',
     'Hatırlatma: {{title}} görevinin süresi {{deadlineAt}} tarihinde doluyor. Aç: {{link}}')
) AS seed(template_key, locale, subject, body)
ON CONFLICT (tenant_id, template_key, locale) DO NOTHING;
