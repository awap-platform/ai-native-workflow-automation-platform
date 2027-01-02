# Observability metric map

Prometheus names below are the Micrometer meter names with `.` → `_`; counters gain `_total`,
timers/histograms gain `_seconds_bucket`/`_seconds_count`/`_seconds_sum`. The machine-readable list
lives in [`infra/grafana/metric-catalog.json`](../infra/grafana/metric-catalog.json) and is enforced
by the dashboard/alert tests in CI.

| Micrometer meter | Prometheus name | Emitted by | Dashboard panel | Alert |
|---|---|---|---|---|
| `awap.workflow.success` | `awap_workflow_success_total` | `AnalyticsService` | Workflow success vs failure rate, Workflow failure ratio | `AwapWorkflowFailureRateHigh` |
| `awap.workflow.failure` | `awap_workflow_failure_total` | `AnalyticsService` | same | `AwapWorkflowFailureRateHigh` |
| `awap.task.completed` | `awap_task_completed_total` | `AnalyticsService` | Task completion rate | – |
| `awap.task.decisions` | `awap_task_decisions_total` | `TaskService` | Task decisions | – |
| `awap.process.duration` | `awap_process_duration_seconds_*` | `AnalyticsService` | Workflow process duration p95 | – |
| `awap.sla.breaches` | `awap_sla_breaches_total` | `SlaBreachDetector` (tags `tenant`, bounded `source` and `severity`; unexpected values normalize to `UNKNOWN`) | SLA breaches (1h) | – |
| `awap.sla.monthly.reports` | `awap_sla_monthly_reports_total` | `SlaMonthlyReportService` and `SlaMonthlyReportScheduler` (tag `result` = `success`, `failure` or `notification_failed`) | – | – |
| `awap.sla.monthly.report.duration` | `awap_sla_monthly_report_duration_seconds_*` | `SlaMonthlyReportService` (generation timer) | – | – |
| `awap.incident.breaches` | `awap_incident_breaches_total` | `IncidentTimerService` (tags `scope` RESPONSE/RESOLUTION and `severity`) | – | – |
| `awap.notification.deliveries` | `awap_notification_deliveries_total` | `NotificationService` | Notification deliveries and failures | – |
| `awap.notification.attempts` | `awap_notification_attempts_total` | `NotificationService` | Notification deliveries and failures | – |
| `awap.notification.dispatch.latency` | `awap_notification_dispatch_latency_seconds_*` | `NotificationService` | Notification retry lag and dispatch latency | – |
| `awap.notification.retry.lag` | `awap_notification_retry_lag_seconds_*` | `NotificationService` | Notification retry lag and dispatch latency | `AwapNotificationRetryLagHigh` |
| `awap.saga.steps` | `awap_saga_steps_total` | `SagaMetrics` | – (saga panel/API) | `AwapSagaCompensationFailures` |
| `awap.saga.compensation.retries` | `awap_saga_compensation_retries_total` | `SagaMetrics` | – (saga panel/API) | `AwapSagaCompensationRetriesHigh` |
| `awap.saga.duration` | `awap_saga_duration_seconds_*` | `SagaMetrics` | – (saga panel/API) | – |
| `awap.idempotency.races` | `awap_idempotency_races_total` | `IdempotencyRaceMetrics` | – (engine alerts) | `AwapIdempotencyRaceErrors` |
| `awap.workflow.expression.validations` | `awap_workflow_expression_validations_total` | `WorkflowExpressionValidationService` | – (designer inline feedback) | `AwapWorkflowExpressionValidationFailures` |
| `awap.outbox.pending` | `awap_outbox_pending` | `OutboxRelayService` (gauge) | Outbox backlog, relay rate and DLQ | `AwapOutboxBacklogStuck` |
| `awap.outbox.events` | `awap_outbox_events_total` | `OutboxRelayService` | Outbox backlog, relay rate and DLQ | – |
| `awap.executionlog.retention.purged` | `awap_executionlog_retention_purged_total` | `ExecutionLogRetentionScheduler` (tag `tenant`) | – | – |
| `awap.executionlog.retention.archive_failed` | `awap_executionlog_retention_archive_failed_total` | `ExecutionLogRetentionScheduler` (tag `tenant`) | – | – |
| `awap.workflowdata.retention.archived` | `awap_workflowdata_retention_archived_total` | `WorkflowDataRetentionScheduler` (tags `class`, `tenant`) | – | – |
| `awap.workflowdata.retention.purged` | `awap_workflowdata_retention_purged_total` | `WorkflowDataRetentionScheduler` (tags `class`, `tenant`) | – | – |
| `awap.workflowdata.retention.archive_failed` | `awap_workflowdata_retention_archive_failed_total` | `WorkflowDataRetentionScheduler` (tags `class`, `tenant`) | – | – |
| `awap.dlq.messages` | `awap_dlq_messages_total` | `DlqConsumer` | Outbox backlog, relay rate and DLQ | `AwapWebhookDeadGrowth` |
| `awap.document.sse.connections` | `awap_document_sse_connections` | `DocumentScanMetrics` (gauge) | Document scan stream health | `AwapDocumentSseConnectionsHigh` |
| `awap.document.sse.connected` | `awap_document_sse_connected_total` | `DocumentScanMetrics` | Document scan stream health | – |
| `awap.document.sse.disconnected` | `awap_document_sse_disconnected_total` | `DocumentScanMetrics` | Document scan stream health | – |
| `awap.document.sse.events` | `awap_document_sse_events_total` | `DocumentScanMetrics` | Document scan stream health | – |
| `awap.document.scan.status.latency` | `awap_document_scan_status_latency_seconds_*` | `DocumentScanMetrics` | Document scan status latency | – |
| `awap.ai.routing` | `awap_ai_routing_total` | `AiNodeService` | AI routing by tier/model | – |
| `awap.knowledge.search` | `awap_knowledge_search_total` | `KnowledgeSearchService` | Knowledge search backend (OpenSearch/metadata) | – |
| `awap.knowledge.index.chunks` | `awap_knowledge_index_chunks_total` | `KnowledgeSearchService` | Indexed knowledge chunks | – |
| `awap.knowledge.index.failures` | `awap_knowledge_index_failures_total` | `KnowledgeSearchService` | Knowledge indexing failures | – |
| `awap.knowledge.embedding.fallback` | `awap_knowledge_embedding_fallback_total` | `HttpEmbeddingVectorizer` | Learned provider lexical fallback reason | – |
| `awap.knowledge.embedding.requests` | `awap_knowledge_embedding_requests_total` | `HttpEmbeddingVectorizer` | Learned provider HTTP outcomes | – |
| `awap.knowledge.embedding.cache` | `awap_knowledge_embedding_cache_total` | `HttpEmbeddingVectorizer` | Provider cache hits and misses | – |
| `awap.ai.llm.calls` | `awap_ai_llm_calls_total` | AI layer `prometheus_metrics` (job `awap-ai-layer`) | – | `AwapAiErrorRateHigh` |
| `awap.ai.llm.tokens` | `awap_ai_llm_tokens_total` | AI layer `prometheus_metrics` | – | – |
| `awap.ai.llm.store.unavailable` | `awap_ai_llm_store_unavailable_total` | AI layer `prometheus_metrics` | – | `AwapAiErrorRateHigh` |
| `awap.backup.last.run.failed` | `awap_backup_last_run_failed` | `backup-metrics-reporter` (Pushgateway, job `awap-pg-backup`) | – | `AwapBackupJobFailed` |
| `awap.backup.last.success.timestamp` | `awap_backup_last_success_timestamp_seconds` | `backup-metrics-reporter` (Pushgateway) | – | `AwapBackupMissing`, `AwapBackupMetricsMissing` |
| `awap.restore.drill.last.run.failed` | `awap_restore_drill_last_run_failed` | `backup-metrics-reporter` restore mode (Pushgateway) | – | `AwapRestoreDrillFailed` |
| `awap.restore.drill.last.success.timestamp` | `awap_restore_drill_last_success_timestamp_seconds` | `backup-metrics-reporter` restore mode (Pushgateway) | – | – |
| `awap.restore.drill.last.run.duration` | `awap_restore_drill_last_run_duration_seconds` | `backup-metrics-reporter` restore mode (Pushgateway) | – | – |
| `awap.restore.drill.measured.rpo` | `awap_restore_drill_measured_rpo_seconds` | `backup-metrics-reporter` restore mode (Pushgateway) | – | `AwapRestoreRpoBreach` |
| HTTP observations | `http_server_requests_seconds_count` | Spring Boot | Outbox backlog, relay rate and DLQ (5xx) | `AwapHighErrorRate`, `AwapHighLatency` |

SLO recording rules (issues #659 and #660) turn these counters and histograms into the
`awap:slo:*` series behind the five `SLO:` dashboard panels; each panel carries a `sloId` that
must exist in [`infra/observability/slo.json`](../infra/observability/slo.json).

Scrape jobs (issue #409): local Compose uses `job="awap-backend"` (`backend:8080`),
`job="awap-ai-layer"` (`ai-layer:8000/metrics`) and `job="awap-frontend-rum"`. Production renders
`infra/k8s/overlays/prod/prometheus.prod.yml` as the `awap-prometheus-config` ConfigMap, with the
same job names pointing at the `awap-prod` Services and `external_labels: {env: prod}`.

## Live validation (issue #160)

The dashboard JSON, metric catalog and alert file were previously validated by parsing only
(`node:test` + `promtool check rules`). Issue #160 adds execution of the real PromQL against a
running Prometheus.

### Local Prometheus

`infra/docker-compose.yml` now provisions five pieces needed for an end-to-end check:

| Component | Role |
|---|---|
| `backend` | Exposes `/actuator/prometheus`; scraped as job `awap-backend`. |
| `postgres-exporter` | Exposes the replication-slot series; scraped as job `awap-postgres-exporter`. |
| `prometheus` | Mounts `prometheus.yml`, `alert-rules.yml` and `cdc-alert-rules.yml` (previously the rule files were not mounted, so a local Prometheus loaded no rules at all). |
| `grafana` | Provisions the pinned `prometheus` datasource UID and `awap.json` through the `dashboards.yml` file provider. |

Start the stack and confirm both targets are `UP`:

```bash
docker compose -f infra/docker-compose.yml up -d postgres postgres-exporter prometheus backend
curl -s http://localhost:9090/api/v1/targets | jq '.data.activeTargets[].labels'
```

`pg_replication_slots_active` and `pg_replication_slots_pg_wal_lsn_diff` only appear once the
Debezium connector has created the `awap_outbox` slot; until then the CDC rules stay silent by
design and the series are simply absent.

### Query execution script

[`infra/prometheus/validate-live-queries.mjs`](../infra/prometheus/validate-live-queries.mjs)
executes every target in the provisioned dashboard. Without arguments it starts
[`synthetic-metrics.mjs`](../infra/prometheus/synthetic-metrics.mjs) (one representative series
for every metric the panels and alerts reference) and a throwaway `prom/prometheus:v2.55.0`
container; with `PROMETHEUS_LIVE_URL` it checks an already-running Prometheus instead.

```bash
node infra/prometheus/validate-live-queries.mjs
# or, against the Compose Prometheus after real traffic:
PROMETHEUS_LIVE_URL=http://localhost:9090 node infra/prometheus/validate-live-queries.mjs
```

It fails unless:

- `up{job="awap-backend"} == 1` and `up{job="awap-postgres-exporter"} == 1`,
- both CDC exporter series exist,
- every panel target returns at least one series with the `$tenant`/`$channel` variables set to
  `.*` (Grafana's "All"),
- every tenant/channel-filtered target returns the explicitly expected empty result for the
  sentinel `__awap_no_data__` (the "tenant with no data" case from #130).

Panel expectations are declared in
[`infra/grafana/query-expectations.json`](../infra/grafana/query-expectations.json); a new panel
must be added there before the script (and the static `node:test` suite) accepts it.

### Alert firing tests

[`infra/prometheus/test/alert-rules.test.yml`](../infra/prometheus/test/alert-rules.test.yml)
runs the real rule file through `promtool test rules` and (issue 741) covers every alert and
recording rule declared there: firing fixtures for every threshold alert plus `promql_expr_test`
samples for the fourteen SLO recording rules. The CDC suite
([`cdc-alert-rules.test.yml`](../infra/prometheus/test/cdc-alert-rules.test.yml)) and the RUM suite
([`rum-alert-rules.test.yml`](../infra/prometheus/test/rum-alert-rules.test.yml)) cover their rule
files the same way:

```bash
docker run --rm -v "$PWD/infra/prometheus:/etc/prometheus" \
  --entrypoint promtool prom/prometheus:v2.55.0 \
  test rules /etc/prometheus/test/alert-rules.test.yml
docker run --rm -v "$PWD/infra/prometheus:/etc/prometheus" \
  --entrypoint promtool prom/prometheus:v2.55.0 \
  test rules /etc/prometheus/test/rum-alert-rules.test.yml
```

The suites assert the exact alert labels and the rendered annotations (including `runbook_url`),
so a broken template or a removed runbook link fails CI as well. The
`ruleTestCoverage.test.mjs` guard fails when a declared alert or recording rule has no entry in
its promtool suite, or when CI stops running one of the suites.

### Findings

1. **Instance-down alert watched a job that did not exist.** `AwapInstanceDown` used
   `up{job="awap-identity"}`, but `prometheus.yml` scrapes the backend as `awap-backend`. The
   alert could never fire. It now watches `awap-backend`; a promtool case covers it.
2. **Local Prometheus never loaded the alert rules.** Only `prometheus.yml` was bind-mounted, so
   `rule_files: [alert-rules.yml, cdc-alert-rules.yml]` referenced files that were absent inside
   the container. Both files are mounted now.
3. **No CDC exporter existed.** `cdc-alert-rules.yml` needed `postgres_exporter`, which was not
   part of the stack. A `postgres-exporter` service with `--collector.replication_slot` is
   provisioned and scraped as `awap-postgres-exporter`.
4. **Every panel query returns data with representative series.** The script loads the alert
   rules so the SLO recording rules evaluate and resolves all twenty panels (thirty target
   queries) plus the sentinel-empty variants with the scrape and CDC checks, 44 checks in total.
5. **Counter resets stay safe.** Every dashboard target uses `rate()`/`increase()`, so the
   restart-induced counter reset test from #130 is covered by construction.
6. **The retry-lag panel is legitimately empty when nothing retried.** The synthetic scenario
   supplies retry observations, so the panel is asserted as `series`; the sentinel variant proves
   the empty path renders without an error. A real stack with zero retries shows "No data" rather
   than an error panel.
7. **Grafana never loaded the dashboard and the datasource UID did not match.** Compose mounted
   only the datasource directory, there was no dashboard file provider, and `datasource.yml` had
   no `uid` — so Grafana generated a random UID while every panel references `uid: prometheus`.
   The provider ([`provisioning/dashboards/dashboards.yml`](../infra/grafana/provisioning/dashboards/dashboards.yml))
   and the pinned datasource UID are now provisioned and covered by the dashboard tests.

## Notes

- Tenant labels: workflow counters carry `tenant`; the dashboard's `tenant` template variable is
  `includeAll` so operators can narrow to a single tenant. Cardinality is bounded by the tenant
  count (one series per tenant), not by request volume.
- Counter resets (pod restarts) are handled because every query uses `rate()`/`increase()`.
- Notification retries are only recorded when `attempts > 1`, so the retry-lag panel stays empty
  when nothing needs retrying instead of showing zeros.
- `awap_outbox_pending` is a gauge with an `AtomicLong` registered once; Micrometer re-reads it on
  every scrape, so the value tracks the latest relay tick rather than a stale number.
- `pg_replication_slots_active` and `pg_replication_slots_pg_wal_lsn_diff` come from
  `postgres_exporter` (job `awap-postgres-exporter`), not from the backend; they are catalogued for
  the CDC rules in [`cdc-alert-rules.yml`](../infra/prometheus/cdc-alert-rules.yml).
- Empty metrics render as "No data" in Grafana; the panel JSON does not set `noValue` overrides, so
  an empty tenant never produces a red error panel.
- `awap_document_sse_connections` is a gauge over an `AtomicInteger` held by
  `DocumentScanMetrics`; it tracks open streams across all tenants on the replica. The status
  latency timer runs from the file status transition (`occurredAt`) to the successful SSE write, so
  it includes any in-process fan-out delay but excludes client render time.

## Release guard and RUM (phase 10)

The release-guard alerts use existing catalogued series, so no new backend
instrumentation is required:

| Alert | Series | Budget |
|---|---|---|
| `AwapReleaseCanaryFailureRate` | `awap_workflow_failure_total`, `awap_workflow_success_total` | failure ratio ≤ 5% during the canary window |
| `AwapReleaseCanaryLatencyP95` | `awap_process_duration_seconds_bucket` | p95 ≤ 1.5 s |
| `AwapReleaseCanaryDlqGrowth` | `awap_dlq_messages_total` | zero new dead letters |

## Session metrics (issue #423)

| Metric | Type | Labels | Meaning |
| --- | --- | --- | --- |
| `awap_auth_refresh_reuse_total` | counter | `tenant` | Refresh token presented after rotation outside the grace window; the family is revoked. Alert on `> 0`. |
| `awap_auth_refresh_grace_reissue_total` | counter | `tenant` | Concurrent refreshes absorbed by `awap.auth.refresh-grace-seconds`; a warning signal, not a compromise. |

Alert rules live in [`infra/observability/alerts/auth-session.rules.yml`](../infra/observability/alerts/auth-session.rules.yml)
and are covered by [`auth-session.rules.test.yml`](../infra/observability/alerts/auth-session.rules.test.yml)
(`promtool test rules infra/observability/alerts/auth-session.rules.test.yml`).

Real-user monitoring is separate: browser Web Vitals arrive at
`POST /api/rum` as a structured `rum-vital` log line. The schema, redaction,
flag (`rum_vitals`) and the step-by-step integration with Prometheus/Grafana are
documented in [`observability-rum.md`](observability-rum.md). No RUM dashboard
or alert is claimed until the log pipeline exports the metric.

## Mobile push device tokens (issue #632)

| Metric | Type | Labels | Meaning |
| --- | --- | --- | --- |
| `awap_push_devices_registered_total` | counter | `platform` | Device tokens registered for a caller. |
| `awap_push_notifications_sent_total` | counter | none | Push delivery attempts expanded per active device token. |
| `awap_push_notifications_skipped_total` | counter | `reason` | Push triggers skipped because the recipient has no active token. |
| `awap_push_tokens_revoked_total` | counter | `reason` | Tokens revoked explicitly, by user deletion or by a permanent provider rejection. |

## Notification channel preferences (issue #633)

| Metric | Type | Labels | Meaning |
| --- | --- | --- | --- |
| `awap_notification_preferences_applied_total` | counter | `category`, `requested`, `channel`, `reason` | Channel resolved for a notification before dispatch (`requested`, `fallback` or `mandatory`). |

## Chat destinations (issue #634)

| Metric | Type | Labels | Meaning |
| --- | --- | --- | --- |
| `awap_notification_chat_destinations_changed_total` | counter | `action`, `channel` | Chat destination created, updated, toggled or deleted. |
| `awap_notification_chat_destinations_probed_total` | counter | `channel`, `result` | Test-connection probes by outcome. |
