-- Issue 630: incident records, severity classification and append-only incident timeline.
--
-- Incidents carry the Sev1/Sev2/Sev3 tier from docs/incident-response-runbook.md, the response
-- and resolution due instants, durable timer markers (one warning and one breach per deadline) and
-- an optimistic-locking version. The timeline table is append-only: a trigger rejects updates and
-- deletes, and the RLS policies grant only SELECT/INSERT.

CREATE TABLE incidents (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL,
    title VARCHAR(255) NOT NULL,
    summary VARCHAR(2000),
    severity VARCHAR(8) NOT NULL,
    default_severity VARCHAR(8) NOT NULL,
    override_applied BOOLEAN NOT NULL DEFAULT FALSE,
    override_justification VARCHAR(1000),
    impact_criteria TEXT NOT NULL,
    status VARCHAR(16) NOT NULL,
    opened_at TIMESTAMPTZ NOT NULL,
    acknowledged_at TIMESTAMPTZ,
    resolved_at TIMESTAMPTZ,
    closed_at TIMESTAMPTZ,
    response_due_at TIMESTAMPTZ NOT NULL,
    resolution_due_at TIMESTAMPTZ NOT NULL,
    response_warning_sent_at TIMESTAMPTZ,
    response_breached_at TIMESTAMPTZ,
    resolution_warning_sent_at TIMESTAMPTZ,
    resolution_breached_at TIMESTAMPTZ,
    version BIGINT NOT NULL DEFAULT 0,
    created_by UUID,
    updated_by UUID,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT ck_incidents_severity CHECK (severity IN ('SEV1', 'SEV2', 'SEV3')),
    CONSTRAINT ck_incidents_default_severity CHECK (default_severity IN ('SEV1', 'SEV2', 'SEV3')),
    CONSTRAINT ck_incidents_status CHECK (status IN ('OPEN', 'ACKNOWLEDGED', 'RESOLVED', 'CLOSED')),
    CONSTRAINT ck_incidents_deadlines CHECK (response_due_at < resolution_due_at),
    CONSTRAINT ck_incidents_title_length CHECK (char_length(title) BETWEEN 1 AND 255),
    CONSTRAINT ck_incidents_override
        CHECK (override_applied = FALSE OR override_justification IS NOT NULL)
);

CREATE INDEX idx_incidents_tenant_opened
    ON incidents (tenant_id, opened_at DESC, id DESC);

CREATE INDEX idx_incidents_timers
    ON incidents (tenant_id, response_due_at, resolution_due_at)
    WHERE status IN ('OPEN', 'ACKNOWLEDGED');

ALTER TABLE incidents ENABLE ROW LEVEL SECURITY;
ALTER TABLE incidents FORCE ROW LEVEL SECURITY;
CREATE POLICY incidents_isolation ON incidents
    USING (tenant_id = current_setting('awap.tenant_id', true)::uuid);
CREATE POLICY incidents_insert ON incidents FOR INSERT
    WITH CHECK (tenant_id = current_setting('awap.tenant_id', true)::uuid);
CREATE POLICY incidents_update ON incidents FOR UPDATE
    USING (tenant_id = current_setting('awap.tenant_id', true)::uuid)
    WITH CHECK (tenant_id = current_setting('awap.tenant_id', true)::uuid);

CREATE TABLE incident_events (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL,
    incident_id UUID NOT NULL REFERENCES incidents(id),
    event_type VARCHAR(32) NOT NULL,
    actor_id UUID,
    detail VARCHAR(2000),
    occurred_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX idx_incident_events_incident
    ON incident_events (incident_id, occurred_at ASC, id ASC);

ALTER TABLE incident_events ENABLE ROW LEVEL SECURITY;
ALTER TABLE incident_events FORCE ROW LEVEL SECURITY;
CREATE POLICY incident_events_isolation ON incident_events
    USING (tenant_id = current_setting('awap.tenant_id', true)::uuid);
CREATE POLICY incident_events_insert ON incident_events FOR INSERT
    WITH CHECK (tenant_id = current_setting('awap.tenant_id', true)::uuid);

CREATE FUNCTION incident_events_append_only() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'incident timeline is append-only';
END;
$$;

CREATE TRIGGER trg_incident_events_append_only
    BEFORE UPDATE OR DELETE ON incident_events
    FOR EACH ROW EXECUTE FUNCTION incident_events_append_only();

-- Built-in incident notification templates for existing tenants. Placeholders: {{incidentId}},
-- {{title}}, {{severity}}, {{dueAt}}, {{link}}.
INSERT INTO notification_templates
    (id, tenant_id, template_key, locale, subject, body, version, active, created_at, updated_at)
SELECT gen_random_uuid(), t.id, seed.template_key, seed.locale, seed.subject, seed.body,
       0, TRUE, now(), now()
FROM tenants t
CROSS JOIN (VALUES
    ('incident-warning', 'en', 'Incident {{incidentId}} approaching SLA deadline',
     'Incident {{incidentId}} ({{severity}}) "{{title}}" is due at {{dueAt}}. Open: {{link}}'),
    ('incident-warning', 'tr', 'Olay {{incidentId}} SLA süresine yaklaşıyor',
     'Olay {{incidentId}} ({{severity}}) "{{title}}" süresi {{dueAt}} tarihinde doluyor. Aç: {{link}}'),
    ('incident-breach', 'en', 'Incident {{incidentId}} breached SLA deadline',
     'Incident {{incidentId}} ({{severity}}) "{{title}}" passed its deadline {{dueAt}}. Open: {{link}}'),
    ('incident-breach', 'tr', 'Olay {{incidentId}} SLA süresini aştı',
     'Olay {{incidentId}} ({{severity}}) "{{title}}" süresi {{dueAt}} tarihinde geçti. Aç: {{link}}')
) AS seed(template_key, locale, subject, body)
ON CONFLICT (tenant_id, template_key, locale) DO NOTHING;
