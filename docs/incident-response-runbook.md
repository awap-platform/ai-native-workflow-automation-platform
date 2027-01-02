# Incident response and on-call runbook

## Severity classification

| Sev | Definition | Response target | Resolution target | Paging |
|---|---|---|---|---|
| Sev1 | Platform outage, data loss/leak, security breach, tenant-wide workflow stoppage | 15 minutes | 4 hours | Primary + secondary on-call, management bridge |
| Sev2 | Degraded core workflow (e.g. notifications delayed, one module failing) | 1 hour | 1 business day | Primary on-call |
| Sev3 | Non-urgent defect or single-tenant inconvenience | 1 business day | Next scheduled release | Ticket queue |

These tiers mirror the SLA and support model in `docs/intent.md`.

## On-call rotation

The rotation, escalation path, handover notes, destinations and alert routes are versioned in
[`infra/oncall/rotation.json`](../infra/oncall/rotation.json) with the JSON schema in
[`infra/oncall/rotation.schema.json`](../infra/oncall/rotation.schema.json). Contacts are role
aliases and channel names only; personal email addresses and phone numbers are forbidden in the
repository and are supplied by the paging provider or secret store. The table below is generated
from the config; `scripts/validate-oncall-rotation.mjs` fails CI when a week is missing, weeks
overlap, a contact is deleted or empty, a critical alert has no paging route, or this table drifts
from the config.

<!-- oncall-rotation:start -->
| Week starting (UTC) | Primary | Secondary | Handover note |
|---|---|---|---|
| 2026-12-28 | `primary-a` (Primary on-call engineer (rotation A)) | `secondary-a` (Secondary on-call engineer (rotation A)) | Review open incidents, active alerts and in-flight releases before handover. Confirm backup and restore drill status and cover primary escalations. |
| 2027-01-04 | `primary-b` (Primary on-call engineer (rotation B)) | `secondary-b` (Secondary on-call engineer (rotation B)) | Review SLO burn, open incidents and weekend changes before taking the pager. Check the alert backlog and confirm the paging test was received. |
| 2027-01-11 | `primary-a` (Primary on-call engineer (rotation A)) | `secondary-a` (Secondary on-call engineer (rotation A)) | Review open incidents, active alerts and in-flight releases before handover. Confirm backup and restore drill status and cover primary escalations. |
| 2027-01-18 | `primary-b` (Primary on-call engineer (rotation B)) | `secondary-b` (Secondary on-call engineer (rotation B)) | Review SLO burn, open incidents and weekend changes before taking the pager. Check the alert backlog and confirm the paging test was received. |
| 2027-01-25 | `primary-a` (Primary on-call engineer (rotation A)) | `secondary-a` (Secondary on-call engineer (rotation A)) | Review open incidents, active alerts and in-flight releases before handover. Confirm backup and restore drill status and cover primary escalations. |
| 2027-02-01 | `primary-b` (Primary on-call engineer (rotation B)) | `secondary-b` (Secondary on-call engineer (rotation B)) | Review SLO burn, open incidents and weekend changes before taking the pager. Check the alert backlog and confirm the paging test was received. |
| 2027-02-08 | `primary-a` (Primary on-call engineer (rotation A)) | `secondary-a` (Secondary on-call engineer (rotation A)) | Review open incidents, active alerts and in-flight releases before handover. Confirm backup and restore drill status and cover primary escalations. |
| 2027-02-15 | `primary-b` (Primary on-call engineer (rotation B)) | `secondary-b` (Secondary on-call engineer (rotation B)) | Review SLO burn, open incidents and weekend changes before taking the pager. Check the alert backlog and confirm the paging test was received. |
| 2027-02-22 | `primary-a` (Primary on-call engineer (rotation A)) | `secondary-a` (Secondary on-call engineer (rotation A)) | Review open incidents, active alerts and in-flight releases before handover. Confirm backup and restore drill status and cover primary escalations. |
| 2027-03-01 | `primary-b` (Primary on-call engineer (rotation B)) | `secondary-b` (Secondary on-call engineer (rotation B)) | Review SLO burn, open incidents and weekend changes before taking the pager. Check the alert backlog and confirm the paging test was received. |
| 2027-03-08 | `primary-a` (Primary on-call engineer (rotation A)) | `secondary-a` (Secondary on-call engineer (rotation A)) | Review open incidents, active alerts and in-flight releases before handover. Confirm backup and restore drill status and cover primary escalations. |
| 2027-03-15 | `primary-b` (Primary on-call engineer (rotation B)) | `secondary-b` (Secondary on-call engineer (rotation B)) | Review SLO burn, open incidents and weekend changes before taking the pager. Check the alert backlog and confirm the paging test was received. |

- Configuration owner: Platform SRE lead; rotation window starts 2026-12-28 (12 weeks, UTC).
- Handover: every Monday at 09:00 UTC; reminder job runs at `45 8 * * 1` and notifies outgoing primary and secondary, incoming primary and secondary, and the #awap-oncall.
- Escalation (Sev1): primary -> secondary -> engineering-lead -> security-owner. Sev2: primary -> secondary -> engineering-lead.
- Paging provider: `alertmanager-webhook` configured in `infra/prometheus/alertmanager.yml`; webhook secret ref `ONCALL_PAGING_WEBHOOK_URL`; fallback channel #awap-oncall.
- Paging test: `AwapPagingTest` on schedule `0 9 * * 1`; confirm acknowledgement within 15 minutes.

| Route | Matchers | Paging destination | Escalation | Fallback |
|---|---|---|---|---|
| critical-paging | severity=critical | `oncall-primary` | none | `oncall-channel` |
| warning-paging | severity=warning | `oncall-primary` | none | `oncall-channel` |
| critical-backup-escalation | severity=critical, service=backup | `oncall-primary` | `engineering-lead` | `oncall-channel` |
<!-- oncall-rotation:end -->

### Paging provider integration

- **Routing:** `infra/prometheus/alertmanager.yml` routes `severity="critical"` and
  `severity="warning"` alerts to the `oncall-primary` paging receiver and continues to the
  `oncall-channel` receiver; `default` is the on-call channel fallback. Every destination in the
  versioned config has a matching receiver, and every critical alert must match a paging route.
- **Provider setup:** `paging_provider` in the rotation config names the `alertmanager-webhook`
  provider, its config file and the `ONCALL_PAGING_WEBHOOK_URL` secret reference. The bridge
  resolves the webhook secret from the secret store at runtime; no webhook URL or token is committed.
  Configure the provider to call the bridge paths `/page/primary`, `/page/secondary`,
  `/page/engineering-lead`, `/page/security-owner` and `/channel/oncall`.
- **Handover reminder job:** `.github/workflows/oncall-handover.yml` runs every Monday at 08:45 UTC
  (`45 8 * * 1`), validates the rotation, and runs `scripts/oncall-handover-reminder.mjs`. The
  generated reminder is addressed to the outgoing primary and secondary, the incoming primary and
  secondary, and the `#awap-oncall` channel, and is uploaded as a workflow artifact. Set
  `ONCALL_REMINDER_WEBHOOK_URL` to post it to the channel automatically.
- **Paging path test:** every Monday after handover the synthetic `AwapPagingTest` alert fires on
  schedule `0 9 * * 1`. The incoming primary must acknowledge it within 15 minutes in the provider;
  record the acknowledgement in the handover note. If the test is not acknowledged, page the
  secondary, then the engineering lead, using the escalation path.
- **Fallback when the provider is down:** Alertmanager keeps the `oncall-channel` and `default`
  receivers active alongside the paging receiver, so alerts still reach `#awap-oncall`. The on-call
  engineer posts the alert payload in `#awap-oncall`, pages the secondary directly through the
  secondary destination, and records the provider outage as an incident until the webhook path is
  restored.

### Local handover and paging drill (issue 751)

The local drill validates the 12 week rotation, contacts, providers and Alertmanager routing and
generates handover reminders for the upcoming weeks with deterministic dates:

```sh
node scripts/validate-oncall-rotation.mjs
node scripts/oncall-handover-reminder.mjs --date 2027-01-04 --format markdown
node scripts/oncall-handover-reminder.mjs --date 2027-01-11 --format json
node --test scripts/test/oncallRotation.test.mjs
```

Verified on 2027-01-02: the validator reports 12 weeks, 3 alert routes, 6 contacts and the
`alertmanager-webhook` paging provider. The 2027-01-04 handover reminder lists outgoing
primary-a/secondary-a, incoming primary-b/secondary-b and the `#awap-oncall` channel; the
2027-01-11 reminder swaps the two pairs and keeps the same five recipients. Alertmanager route
fixtures assert `severity="critical"` and `severity="warning"` both reach `oncall-primary` and
continue to `oncall-channel` fallback. Passing a non-Monday date normalizes to that week's Monday
in UTC; a missing `ONCALL_REMINDER_WEBHOOK_URL` prints and records the documented channel
fallback instead of claiming delivery.

Alerts route to the on-call channel from Prometheus rules in
[`infra/prometheus/alert-rules.yml`](../infra/prometheus/alert-rules.yml) (each rule carries
`severity`, `summary`, `description` and `runbook_url` pointing to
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

## Operational incident records (issue 663)

Operational records live under [`docs/incidents/`](incidents/README.md) using the redacted
[`TEMPLATE.md`](incidents/TEMPLATE.md) and generated postmortems from
[`POSTMORTEM_TEMPLATE.md`](incidents/POSTMORTEM_TEMPLATE.md). The record severity vocabulary
(`SEV1`, `SEV2`, `SEV3`) and classification values (`TENANT_WIDE_OUTAGE`, `DATA_LOSS`,
`SECURITY_EVENT`, `DEGRADED_CORE_WORKFLOW`, `SINGLE_TENANT_INCONVENIENCE`) mirror the product
tenant incident model in issue #630
([`IncidentSeverity.java`](../backend/identity/src/main/java/com/awap/incident/domain/IncidentSeverity.java),
[`IncidentImpact.java`](../backend/identity/src/main/java/com/awap/incident/domain/IncidentImpact.java));
the operational runbook tiers above map `Sev1` to `SEV1`, `Sev2` to `SEV2` and `Sev3` to `SEV3`.

1. A critical alert opens a deduplicated record with `scripts/incident-open.mjs --alert-file alert.json`;
   the alert fingerprint is the idempotency key within a 24 hour window.
2. `scripts/incident-event.mjs` appends captured timeline events.
3. `scripts/incident-postmortem.mjs` fills the postmortem template from the timeline, root cause,
   contributing factors and the required corrective action table (action, owner, due, status);
   `--close` closes Sev1/Sev2 records only after a valid postmortem, while Sev3 may close with the
   lightweight record.
4. `scripts/check-incidents.mjs` runs in CI, verifies owners and due dates on open records, flags
   Sev1/Sev2 postmortems overdue after 5 business days, checks template links and rejects
   credential patterns. Records contain role aliases only, never personal contact details or
   confidential breach data.

## Security incidents

Security incidents additionally follow the notification obligations in
[dpa-template.md](dpa-template.md) and the evidence checklist in
[compliance-inventory.md](compliance-inventory.md). Rotate secrets per
[secret-rotation.md](secret-rotation.md).
