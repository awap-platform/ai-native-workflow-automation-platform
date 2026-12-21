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

## Security incidents

Security incidents additionally follow the notification obligations in
[dpa-template.md](dpa-template.md) and the evidence checklist in
[compliance-inventory.md](compliance-inventory.md). Rotate secrets per
[secret-rotation.md](secret-rotation.md).
