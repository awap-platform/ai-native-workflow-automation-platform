-- Issue 628: tenant SLA contact policy and per-deadline notification dedupe markers.

CREATE TABLE sla_contact_policies (
    tenant_id UUID PRIMARY KEY,
    recipient_user_ids TEXT,
    channel VARCHAR(16),
    updated_by UUID,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

ALTER TABLE sla_contact_policies ENABLE ROW LEVEL SECURITY;
ALTER TABLE sla_contact_policies FORCE ROW LEVEL SECURITY;
CREATE POLICY sla_contact_policies_isolation ON sla_contact_policies
    USING (tenant_id = current_setting('awap.tenant_id', true)::uuid);
CREATE POLICY sla_contact_policies_insert ON sla_contact_policies FOR INSERT
    WITH CHECK (tenant_id = current_setting('awap.tenant_id', true)::uuid);
CREATE POLICY sla_contact_policies_update ON sla_contact_policies FOR UPDATE
    USING (tenant_id = current_setting('awap.tenant_id', true)::uuid)
    WITH CHECK (tenant_id = current_setting('awap.tenant_id', true)::uuid);

CREATE TABLE sla_notification_dedupes (
    tenant_id UUID NOT NULL,
    dedupe_key VARCHAR(200) NOT NULL,
    event_type VARCHAR(32) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT uq_sla_notification_dedupes UNIQUE (tenant_id, dedupe_key)
);

CREATE INDEX idx_sla_notification_dedupes_created
    ON sla_notification_dedupes (tenant_id, created_at DESC);

ALTER TABLE sla_notification_dedupes ENABLE ROW LEVEL SECURITY;
ALTER TABLE sla_notification_dedupes FORCE ROW LEVEL SECURITY;
CREATE POLICY sla_notification_dedupes_isolation ON sla_notification_dedupes
    USING (tenant_id = current_setting('awap.tenant_id', true)::uuid);
CREATE POLICY sla_notification_dedupes_insert ON sla_notification_dedupes FOR INSERT
    WITH CHECK (tenant_id = current_setting('awap.tenant_id', true)::uuid);

-- Seed the customer SLA notification templates for existing tenants. Placeholders: {{title}},
-- {{deadlineAt}}, {{link}} in both locales.
INSERT INTO notification_templates
    (id, tenant_id, template_key, locale, subject, body, version, active, created_at, updated_at)
SELECT gen_random_uuid(), t.id, seed.template_key, seed.locale, seed.subject, seed.body,
       0, TRUE, now(), now()
FROM tenants t
CROSS JOIN (VALUES
    ('sla-warning', 'en', 'SLA warning',
     'SLA warning: {{title}} is due at {{deadlineAt}}. Open: {{link}}'),
    ('sla-warning', 'tr', 'SLA uyarısı',
     'SLA uyarısı: {{title}} görevinin süresi {{deadlineAt}} tarihinde doluyor. Aç: {{link}}'),
    ('sla-breach', 'en', 'SLA breach',
     'SLA breach: {{title}} passed its deadline {{deadlineAt}}. Open: {{link}}'),
    ('sla-breach', 'tr', 'SLA ihlali',
     'SLA ihlali: {{title}} görevinin süresi {{deadlineAt}} tarihinde geçti. Aç: {{link}}')
) AS seed(template_key, locale, subject, body)
ON CONFLICT (tenant_id, template_key, locale) DO NOTHING;
