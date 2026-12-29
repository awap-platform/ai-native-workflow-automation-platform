# SLO catalogue

Generated from `infra/observability/slo.json` by `renderSloTable`; edit the JSON and rerun
the SLO catalogue test to update this table.

- Owner: platform-sre
- Review cadence: monthly
- Error-budget policy: When the remaining error budget reaches zero or a burn-rate alert fires, freeze non-emergency releases and roll back the canary until the budget and burn rate recover.

| SLO | Service | Owner | Objective | Window | SLI metric | Runbook |
|---|---|---|---|---|---|---|
| `backend_http_availability` | backend HTTP API | platform-sre | >= 99.9% | 30d | `http_server_requests_seconds_count` | docs/operations-runbook.md#o3--slo-alerts |
| `backend_http_latency` | backend HTTP API | platform-sre | >= 99% | 30d | `http_server_requests_seconds_bucket` | docs/operations-runbook.md#o3--slo-alerts |
| `frontend_web_vitals` | frontend web application | frontend-team | >= 99% | 7d | `awap_rum_vital_milliseconds` | docs/operations-runbook.md#rum-vitals-alerts |
| `ai_layer_latency` | AI layer | ai-platform | >= 99% | 7d | `awap_ai_request_duration_seconds` | docs/operations-runbook.md#o34--ai-latency-and-async-jobs-issue-290 |
| `ai_layer_error_ratio` | AI layer | ai-platform | >= 99% | 7d | `awap_ai_request_duration_seconds_count` | docs/operations-runbook.md#o34--ai-latency-and-async-jobs-issue-290 |
| `notification_delivery` | notification delivery | messaging-team | >= 99% | 7d | `awap_notification_deliveries_total` | docs/operations-runbook.md#o11--notification-retries-issue-119 |
| `outbox_freshness` | outbox relay | platform-sre | >= 99% | 7d | `awap_outbox_claim_age_seconds_max` | docs/operations-runbook.md#o3--slo-alerts |
| `backup_and_dr_freshness` | backup and DR jobs | operations | >= 99% | 7d | `awap_backup_last_success_timestamp_seconds` | docs/operations-runbook.md#o41-backup-and-replication-alerts |
| `workflow_and_data_integrity` | workflow and data pipeline | platform-sre | >= 99% | 30d | `awap_workflow_success_total` | docs/operations-runbook.md#o3--slo-alerts |

## Review cadence and error-budget policy

When the remaining error budget reaches zero or a burn-rate alert fires, freeze non-emergency releases and roll back the canary until the budget and burn rate recover.
