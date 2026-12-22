-- Tenant notification channel preferences (issue 633).
CREATE TABLE notification_preferences (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL,
    user_id UUID,
    event_category VARCHAR(40) NOT NULL,
    channel VARCHAR(20) NOT NULL,
    enabled BOOLEAN NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT ck_notification_preferences_category
        CHECK (event_category IN ('SECURITY', 'SLA', 'TASK', 'WORKFLOW', 'SYSTEM')),
    CONSTRAINT ck_notification_preferences_channel
        CHECK (channel IN ('EMAIL', 'SMS', 'PUSH', 'WEB', 'WEBHOOK', 'SLACK', 'TEAMS'))
);

CREATE UNIQUE INDEX uq_notification_preferences_tenant
    ON notification_preferences (tenant_id, event_category, channel)
    WHERE user_id IS NULL;

CREATE UNIQUE INDEX uq_notification_preferences_user
    ON notification_preferences (tenant_id, user_id, event_category, channel)
    WHERE user_id IS NOT NULL;

ALTER TABLE notification_preferences ENABLE ROW LEVEL SECURITY;
ALTER TABLE notification_preferences FORCE ROW LEVEL SECURITY;
CREATE POLICY notification_preferences_isolation ON notification_preferences
    USING (tenant_id = current_setting('awap.tenant_id', true)::uuid)
    WITH CHECK (tenant_id = current_setting('awap.tenant_id', true)::uuid);
