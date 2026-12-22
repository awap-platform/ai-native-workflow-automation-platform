# Incident response and on-call runbook

## Severity classification

| Sev | Definition | Response target | Resolution target | Paging |
|---|---|---|---|---|
| Sev1 | Platform outage, data loss/leak, security breach, tenant-wide workflow stoppage | 15 minutes | 4 hours | Primary + secondary on-call, management bridge |
| Sev2 | Degraded core workflow (e.g. notifications delayed, one module failing) | 1 hour | 1 business day | Primary on-call |
| Sev3 | Non-urgent defect or single-tenant inconvenience | 1 business day | Next scheduled release | Ticket queue |

These tiers mirror the SLA and support model in `docs/intent.md`.

## On-call rotation

- Primary and secondary on-call engineers rotate weekly; the schedule lives in the team's calendar
  with a hand-over note every Monday.
- Escalation path: primary on-call → engineering lead → CTO/security owner for Sev1.
- Alerts route to the on-call channel from Prometheus rules in `infra/prometheus/alert-rules.yml`
  (each rule carries `severity`, `summary`, `description` and `runbook_url` pointing to
  [operations-runbook.md](operations-runbook.md)).

## Response procedure

1. **Acknowledge and assign** — acknowledge the page, open an incident channel, assign an incident
   commander for Sev1/Sev2.
2. **Assess** — classify severity, identify affected tenants, check the SLO dashboard and recent
   deploys (`docs/release-runbook.md`).
3. **Contain** — roll back a faulty release (blue-green/canary policy in `infra/release/`), pause
   affected workflows, revoke compromised credentials/tokens, disable a failing notification
   channel without redeploying (`NOTIFICATION_*_ENABLED=false`).
4. **Communicate** — status updates at least every 30 minutes for Sev1; notify affected customers
   through the support channel and, for SLA violations, the automated customer notification path.
5. **Resolve and verify** — confirm recovery with health/metrics and the affected journey's E2E
   test; close the incident log.
6. **Post-incident review** — blameless review within 5 business days for Sev1/Sev2 with
   timeline, root cause, contributing factors and tracked corrective actions.

## SLA breach handling

- SLA timers: approval/task deadlines are set from `approvalSlaMinutes` and stored as `escalate_at`
  (UTC). `TaskEscalationScheduler` detects overdue tasks and publishes `TASK_ESCALATION_DUE`;
  `TaskEscalationService` reassigns to the configured target or falls back to `MANAGER`, then
  `TENANT_ADMIN`, and emits `TASK_ESCALATED` so the notification producer informs the assignee.
- SLA breach notifications use the notification retry/DLQ pipeline; a delivery failure stays in
  the inbox with attempts and dead-letter visibility.
- Automated reporting: `SlaBreachDetector` records one `sla_breaches` row and one `SLA_BREACHED`
  analytics event per missed deadline, increments `awap.sla.breaches`, feeds the dashboard breach
  rate, and exposes `GET /api/v1/analytics/sla-breaches` (JSON or streamed CSV) for report exports.

## Incident records and severity classification (issue 630)

Incidents are tracked in the product so the support SLA can be operated and measured:

- **Classification**: impact criteria `TENANT_WIDE_OUTAGE`, `DATA_LOSS` and `SECURITY_EVENT` default
  to Sev1; `DEGRADED_CORE_WORKFLOW` defaults to Sev2; `SINGLE_TENANT_INCONVENIENCE` defaults to
  Sev3. When several criteria match the highest severity wins. An explicit override is allowed, and
  downgrading the baseline requires a non-blank justification that is stored with the incident.
- **Deadlines**: Sev1 has a 15 minute response target and a 4 hour resolution target; Sev2 has a
  1 hour response target and a 1 business day resolution target; Sev3 has a 1 business day response
  target and resolves at the next weekly release window (Monday 09:00 UTC strictly after the
  response deadline). Business days skip weekends and the UTC holiday dates configured in
  `awap.incident.holidays` (comma separated `YYYY-MM-DD`).
- **Timeline and audit**: every open, update, override, acknowledgement, resolution, close, note
  and timer event appends an immutable `incident_events` row. A database trigger rejects UPDATE and
  DELETE on the timeline; every mutation also writes an `INCIDENT` audit row. Notes are length
  bounded (1000 characters) and never logged or copied into the audit payload; mask secrets or
  personal data before adding a note.
- **Timers and notifications**: `IncidentTimerService` checks open and acknowledged incidents every
  `awap.incident.timer-interval-ms` (default 30000 ms). A response warning fires 5 minutes before
  the response deadline and a resolution warning 1 hour before the resolution deadline; a breach
  fires at each deadline. Each marker is claimed with the optimistic version before the timeline,
  audit and `NOTIFICATION_REQUESTED` rows are written, so concurrent schedulers cannot duplicate a
  warning or breach and noticed resolved incidents emit nothing further. Tenant admins receive the
  `incident-warning` or `incident-breach` template; breach counters increment
  `awap.incident.breaches` with `scope` and `severity` tags.
- **API and UI**: `POST /api/v1/incidents` opens a classified incident, `GET /api/v1/incidents` and
  `GET /api/v1/incidents/{id}` read the list and timeline, `PUT /api/v1/incidents/{id}` updates it,
  `POST /api/v1/incidents/{id}/acknowledge|resolve|close` drive the status graph (`OPEN` to
  `ACKNOWLEDGED`, `OPEN` or `ACKNOWLEDGED` to `RESOLVED`, `RESOLVED` to `CLOSED`) and
  `POST /api/v1/incidents/{id}/notes` appends a note. Endpoints require `USER_MANAGE` and a tenant
  or system admin role; another tenant's incident returns 404. The admin UI lives at
  [`/admin/incidents`](../frontend/components/admin/IncidentAdmin.tsx) and shows the list, severity
  badge, due timers and detail timeline.

## Security incidents

Security incidents additionally follow the notification obligations in
[dpa-template.md](dpa-template.md) and the evidence checklist in
[compliance-inventory.md](compliance-inventory.md). Rotate secrets per
[secret-rotation.md](secret-rotation.md).
