-- Issue 629: immutable per-tenant monthly SLA report artifacts.
--
-- One row per tenant and UTC calendar month. The unique (tenant_id, report_month) key makes
-- scheduled reruns idempotent: a conflicting insert is ignored and the stored row is returned
-- unchanged, so a historical report is never overwritten.

CREATE TABLE sla_monthly_reports (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL,
    report_month DATE NOT NULL,
    period_start TIMESTAMPTZ NOT NULL,
    period_end TIMESTAMPTZ NOT NULL,
    generated_at TIMESTAMPTZ NOT NULL,
    deadlines BIGINT NOT NULL,
    warnings BIGINT NOT NULL,
    breaches BIGINT NOT NULL,
    breach_rate DOUBLE PRECISION NOT NULL,
    payload_json TEXT NOT NULL,
    CONSTRAINT uq_sla_monthly_reports_tenant_month UNIQUE (tenant_id, report_month),
    CONSTRAINT ck_sla_monthly_reports_month_start CHECK (report_month = date_trunc('month', report_month)::date),
    CONSTRAINT ck_sla_monthly_reports_counts CHECK (deadlines >= 0 AND warnings >= 0 AND breaches >= 0),
    CONSTRAINT ck_sla_monthly_reports_period CHECK (period_start < period_end)
);

CREATE INDEX idx_sla_monthly_reports_tenant_generated
    ON sla_monthly_reports (tenant_id, generated_at, id);

ALTER TABLE sla_monthly_reports ENABLE ROW LEVEL SECURITY;
ALTER TABLE sla_monthly_reports FORCE ROW LEVEL SECURITY;
CREATE POLICY sla_monthly_reports_isolation ON sla_monthly_reports
    USING (tenant_id = current_setting('awap.tenant_id', true)::uuid);
CREATE POLICY sla_monthly_reports_insert ON sla_monthly_reports FOR INSERT
    WITH CHECK (tenant_id = current_setting('awap.tenant_id', true)::uuid);

-- Built-in monthly report template for existing tenants. Placeholders: {{month}}, {{reportId}},
-- {{deadlines}}, {{warnings}}, {{breaches}}, {{breachRate}}, {{link}}.
INSERT INTO notification_templates
    (id, tenant_id, template_key, locale, subject, body, version, active, created_at, updated_at)
SELECT gen_random_uuid(), t.id, seed.template_key, seed.locale, seed.subject, seed.body,
       0, TRUE, now(), now()
FROM tenants t
CROSS JOIN (VALUES
    ('sla-monthly-report', 'en', 'Monthly SLA report {{month}}',
     'Monthly SLA report for {{month}}: {{deadlines}} deadlines, {{warnings}} warnings, {{breaches}} breaches (breach rate {{breachRate}}). Report: {{link}}'),
    ('sla-monthly-report', 'tr', 'Aylık SLA raporu {{month}}',
     '{{month}} için aylık SLA raporu: {{deadlines}} süre, {{warnings}} uyarı, {{breaches}} ihlal (ihlal oranı {{breachRate}}). Rapor: {{link}}')
) AS seed(template_key, locale, subject, body)
ON CONFLICT (tenant_id, template_key, locale) DO NOTHING;
