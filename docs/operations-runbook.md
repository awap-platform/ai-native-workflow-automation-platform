# Operations Runbook (İP-4)

## O1 — Dev/Prod config drift prevention

- Runtime configuration is driven by environment variables (`DB_URL`, `CORS_ALLOWED_ORIGINS`,
  `API_ORIGINS`, `OUTBOX_RETENTION_DAYS`, `WEBHOOK_*`, ...) in
  [`application.yml`](../backend/identity/src/main/resources/application.yml),
  [`application-prod.yml`](../backend/identity/src/main/resources/application-prod.yml) and
  [`docker-compose.yml`](../infra/docker-compose.yml).
- Secrets must be injected via Vault (prod) or env (local, see
  [`infra/.env.example`](../infra/.env.example)); never committed.
- Drift check: keep the Kubernetes manifests in
  [`infra/k8s`](../infra/k8s) and the Compose env list in sync with the Spring property names.

## O2 — End-to-end tracing

Micrometer Tracing + OTLP are enabled in
[`application.yml`](../backend/identity/src/main/resources/application.yml) (`management.tracing`,
`management.otlp.tracing.endpoint`). The trace context is propagated through the HTTP filters and
the Kafka producer/consumer headers so a single `traceId` spans the request and the outbox relay.

Verification (one request = one traceId across all spans):

1. Start the stack and send one request through the HTTP API.
2. Query the OTel collector: `curl -s 'http://localhost:4318/v1/traces' | grep -c 'traceId'`.
3. Confirm every span for that request carries the same `traceId` (HTTP → service → outbox →
   Kafka consumer). A span missing the trace context indicates the Kafka header propagation is
   not wired and must be restored.

> The outbox relay reuses the same `KafkaTemplate` bean that Micrometer instruments, so the
> trace context is carried on the Kafka record headers automatically. No explicit header copy is
> required as long as `spring-kafka` observation is enabled.

## O3 — SLO alerts

Defined in [`infra/prometheus/alert-rules.yml`](../infra/prometheus/alert-rules.yml). Every alert
carries `severity`, `summary`, `description` and a `runbook_url` pointing back to this document.

| Alert | Condition | Severity | First action |
|---|---|---|---|
| `AwapDlqMessages` / `AwapDlqMessagesCritical` | DLQ growth > 5 / > 50 in 5m | warning / critical | Inspect the consumer pipeline, replay or park the poison messages |
| `AwapHighErrorRate` | 5xx ratio > 5% for 2m | warning | Check recent deploys and the failing endpoint in the dashboard |
| `AwapHighLatency` | HTTP p95 > 2s for 5m | warning | Compare with the process-duration panel and DB pool saturation |
| `AwapInstanceDown` | scrape target unreachable for 1m | critical | Check pod events, then the readiness probe |
| `AwapMetricsTargetMissing` | no `up{job="awap-backend"}` series for 5m | critical | The target was removed: check the scrape config, service DNS and NetworkPolicy (issue #409) |
| `AwapWorkflowFailureRateHigh` | workflow failure ratio > 20% for 10m | warning | Open the workflow failure panel and the failed instance logs |
| `AwapNotificationRetryLagHigh` | notification retry-lag p95 > 10s for 10m | warning | Check provider status and the delivery attempts in the inbox |
| `AwapWebhookDeadGrowth` | > 10 DLQ messages in 15m | critical | Verify the webhook target allowlist/credentials; inspect dead letters |
| `AwapOutboxBacklogStuck` | `awap_outbox_pending` > 1000 for 15m | critical | Check Kafka reachability and the relay logs; outbox writes are not draining |
| `AwapNodeTimeouts` | node timeout count > 10 in 10m | warning | Inspect `NODE_TIMED_OUT` execution logs to find the node type before re-driving |
| `AwapNodeTimeoutFailures` | terminal timeout failures > 3 in 10m | critical | Check the enforcement mode, fix the slow node, then re-drive failed instances |
| `AwapNodeTimeoutAbandonedWorkers` | abandoned timeout workers > 0 | critical | A node is swallowing interrupts; find the type in the warnings and restart |
| `AwapNodeTimeoutExecutorRejections` | executor rejections > 0 in 5m | warning | Raise `NODE_TIMEOUT_WORKER_THREADS` / `NODE_TIMEOUT_QUEUE_CAPACITY` |

Dashboard: `AWAP platform overview` (`infra/grafana/provisioning/dashboards/awap.json`) with
`tenant` and `channel` template variables. Panel/metric mapping:
[`docs/observability-metrics.md`](../docs/observability-metrics.md).

SLO panels (issue #660), every one linked to a catalogue entry in
[`infra/observability/slo.json`](../infra/observability/slo.json) and backed by the recording rules
from issue #659: `SLO: backend HTTP availability ratio`, `SLO: backend HTTP availability remaining error budget`,
`SLO: backend HTTP availability burn rate short window (5m)`, `SLO: backend HTTP availability burn rate long window (1h)` and
`SLO: backend HTTP latency p95 per service`. The operations proof renders the dashboard against a
live Prometheus with these recording rules loaded and fails if any SLO panel returns no series.

Dashboard and alert definitions are validated in CI: the JSON is parsed and every referenced metric
must exist in [`infra/grafana/metric-catalog.json`](../infra/grafana/metric-catalog.json), and
`promtool check rules` validates the alert file.

### Metrics are missing

Issue #409 chose **option B**: `awap.metrics.public=true` in prod, but the endpoint is reachable
only from the monitoring namespace (NetworkPolicy `awap-backend-ingress`) and the ingress never
routes `/actuator/**`. If the dashboard is empty:

1. `up{job="awap-backend"}` in Prometheus. `0` means the target is down (`AwapInstanceDown`);
   **absent** means the scrape config lost the target (`AwapMetricsTargetMissing`).
2. If absent, confirm the production Prometheus mounted the `awap-prometheus-config` ConfigMap
   rendered by `infra/k8s/overlays/prod/prometheus.prod.yml` and that the target DNS
   (`awap-backend.awap-prod.svc.cluster.local:8080`) resolves.
3. From the monitoring namespace, curl the endpoint:
   `wget -qO- http://awap-backend.awap-prod.svc.cluster.local:8080/actuator/prometheus | head`.
   A 401 means the prod profile did not apply `awap.metrics.public=true`; a timeout means the
   NetworkPolicy or Service is wrong.
4. `GET /actuator/env` from the internet must return 404/403; the ingress has no actuator route.
5. The AI layer exposes `/metrics` (job `awap-ai-layer`); it is internal-only by design.

## O3.1 — Node timeouts

Which node types have a hard cancellation guarantee and which are only measured is documented in
[`node-timeouts.md`](../docs/node-timeouts.md); the rationale is
[ADR 0004](../docs/adr/0004-node-timeout-enforcement.md).

Operating procedure for `AwapNodeTimeouts` / `AwapNodeTimeoutFailures`:

1. Identify the node type: `topk(5, sum by (type) (increase(awap_node_timeout_total[10m])))`.
2. Compare with the budget and the real latency:
   `histogram_quantile(0.99, sum by (le, type) (rate(awap_node_duration_seconds_bucket[10m])))`.
3. Inspect affected instances: `execution_logs` rows with `action = 'NODE_TIMED_OUT'` carry
   `enforcement`, `timeoutSeconds`, `elapsedMs`, `attempt`, `maxAttempts` and `retryScheduled`.
   Only `enforcement = 'ENFORCED'` means the work was actually cancelled; `BEST_EFFORT` means the
   work completed and was then classified as a timeout.
4. If `awap_node_timeout_rejected_total` grows, raise
   `NODE_TIMEOUT_WORKER_THREADS` / `NODE_TIMEOUT_QUEUE_CAPACITY` (bounded — the pool is a
   safety valve, not a throughput tool).
5. If `awap_node_timeout_abandoned` stays above zero, a node is swallowing interrupts. Find the
   node type from the warnings ("Node timeout worker did not stop immediately after cancel"),
   fix the code to honour `InterruptedException`, and restart the instance if the thread never
   exits.
6. Re-drive failures with the workflow retry/recover endpoints once the cause is fixed; both
   `FAILED` and `TIMED_OUT` executions are re-drivable.

Daemon workers idle out after 30s and the executor is drained on shutdown, so a normal restart
does not leave `awap-node-timeout-*` threads behind.

## O3.2 — Per-node retry policies (issue #210)

Every executable node has a configurable `config.retryPolicy` (attempts, delayed backoff, jitter
and retryable error classes); the full contract is in
[`node-retries.md`](../docs/node-retries.md).

Operating procedure for `AwapNodeRetryExhausted`:

1. Identify the affected node types and reasons:
   `sum by (nodeType, reason) (increase(awap_node_retry_exhausted_total[10m]))`.
2. Inspect the node DLQ record (`workflow.node.dlq`) or the `NODE_DLQ` outbox row; it carries
   `workflowInstanceId`, `nodeId`, `attempts`, `maxAttempts`, `reason`, `error` and
   `idempotencyKey`.
3. `reason="PERMANENT"` means the failure was classified as non-retryable (validation,
   authorization, invalid definition/version) or did not match the configured
   `retryableErrorClasses`; fix the definition/input instead of raising attempts.
4. `reason="EXHAUSTED"` means the attempt budget was spent. Check the dependency, then re-drive the
   instance with the workflow retry/recover endpoint (the same execution row and idempotency key are
   reused, so a retry cannot duplicate the side effect).
5. Raise `maxAttempts`/`delaysMs` in the node's `retryPolicy` only after confirming the error is
   transient; the values are validated at definition save time.

## O3.3 — Crash and dependency-failure recovery (issue #211)

The fault-injection suite is tagged `chaos` and excluded from the normal build so PR runs stay
deterministic. It runs in the dedicated `Chaos Recovery` workflow
([`chaos.yml`](../.github/workflows/chaos.yml), PR + nightly) or locally with
`cd backend && ./mvnw -B -Pchaos test`.

| Scenario | Test | Expected recovery |
|---|---|---|
| The engine crashes mid-node | `EngineRecoveryChaosTest` | The last `COMPLETED` node is not re-run; the `RUNNING` node is reset and re-driven. |
| A replay reaches an external call | `EngineRecoveryChaosTest` | The call is suppressed (`NODE_REPLAY_SKIPPED`), the recorded output is reused or the instance fails visibly. |
| The outbox relay dies between claim and publish | `OutboxCrashChaosTest` | The lease is released; reconciliation makes the row claimable and the next relay publishes it exactly once. |
| PostgreSQL is frozen | `PostgresOutageChaosTest` | The claim fails with a bounded `DataAccessException`; after recovery the backlog drains from the same data directory. |
| Kafka is unavailable | `KafkaRestartChaosTest` | A produce fails in bounded time during the outage; committed events survive and duplicate deliveries are deduplicated by business key. |
| A recovery timer fires for a paused workflow | `EngineRecoveryChaosTest` | The paused instance is not advanced and no node side effect runs. |

On a failure, inspect `NODE_RETRY_STARTED`, `NODE_REPLAYED` and `NODE_REPLAY_SKIPPED` execution-log
rows and re-drive the instance with the retry/recover endpoints once the dependency is healthy.
The workflow uploads `backend/identity/target/surefire-reports` (and JVM dumps) as failure
artifacts.

## O4 — Backup & disaster recovery

- PostgreSQL: nightly logical dumps (`pg_dump`) via
  [`base/pg-backup-cronjob.yaml`](../infra/k8s/base/pg-backup-cronjob.yaml) + WAL archiving enabled in
  [`docker-compose.yml`](../infra/docker-compose.yml) (`archive_mode=on`). The Kubernetes dev path
  archives WAL to durable MinIO and staging/prod record managed continuous backup/PITR settings in
  the [`dr-runbook.md`](dr-runbook.md) PITR configuration matrix. `scripts/dr-verify.sh` checks
  archive mode, timeout and lag and `scripts/pitr-drill.sh` measures RPO ≤ 15 minutes with committed
  evidence. `scripts/restore-drill.sh` measures end-to-end RTO through readiness and Flyway
  validation, fails above 14400 seconds (4 hours), records fixture size and a documented production
  projection, and writes append-only JSON/Markdown evidence under `docs/release/evidence/`. The
  weekly `Restore Drill` workflow is mandatory (no `continue-on-error`), fetches backups only from
  the scoped `awap-drill-backups/drills` prefix, uploads evidence on every run, and runs a quarterly
  reminder job that opens or updates a single tracking issue when evidence for the quarter is
  missing. See the
  PITR and RTO sections of [`dr-runbook.md`](dr-runbook.md).
- MinIO: object versioning is enabled by `FileService`; the
  [`base/minio-replication-cronjob.yaml`](../infra/k8s/base/minio-replication-cronjob.yaml) mirrors
  document/file/backup buckets to a DR endpoint.
- Restore drill: [`restore-drill.sh`](../scripts/restore-drill.sh) restores the latest dump into a
  fresh container, verifies Flyway (`flyway_schema_history`) matches, and prints the measured RTO.
  A corrupt/missing backup fails the drill with an `ALERT` log line and a non-zero exit.

### Restore drill procedure

```sh
# Point the drill at a dump and a throwaway restore database.
scripts/restore-drill.sh --backup-file backups/awap-20260101T010000Z.dump.gz \
  --db-url jdbc:postgresql://localhost:5432/awap_restore
```

Record the printed RTO (seconds) after each drill and keep the value in the changelog or an
incident ticket. The target is RPO ≤ 15 minutes (900 seconds) / RTO ≤ 4 hours (14400 seconds), matching `docs/dr-runbook.md`.

## O5 — Secrets management

- [`base/external-secrets.yaml`](../infra/k8s/base/external-secrets.yaml) syncs Vault into Kubernetes via External Secrets; plain text never enters Git. Rotation: [`secret-rotation.md`](secret-rotation.md).
- [`check-secrets.sh`](../scripts/check-secrets.sh) gates the repo: no plain-text `stringData`,
  no committed password/token literals, and a gitleaks full-history scan when available.
- Secret store unreachable policy: **prod fails fast** (Vault enabled and required), **dev degrades**
  (falls back to local env vars). This is configured via `VAULT_ENABLED` / `spring.cloud.vault`.

## O6 — Compliance

The control-to-policy mapping (SOC 2 / ISO 27001 / GDPR-KVKK) lives in
[`compliance-inventory.md`](../docs/compliance-inventory.md): retention windows, right-to-erasure
behaviour and the outbox/execution-log retention mapping.

## O7 — Webhook delivery queue and dead-letter handling

WEBHOOK workflow nodes make the first HTTP attempt synchronously. Retryable failures (transport
errors, 5xx, 408, 429) are persisted in `webhook_deliveries` and retried by `WebhookRetryScheduler`
(5s fixed delay, `FOR UPDATE SKIP LOCKED` claim with a lease token). Permanent failures (any other
4xx) and exhausted budgets end in `status = DEAD` and fail the node and its instance.

Retry schedule: 1s, 5s, 25s, 2m, 10m with up to 20% jitter; `429` honours `Retry-After`. The attempt
budget comes from the node config (`maxAttempts`, default 3, capped at 10) and is stored on the row
as `max_attempts`.

### Metrics and alerts

| Metric | Meaning | Action |
|---|---|---|
| `awap.webhook.attempts{result,status}` | One increment per HTTP attempt (`sent`/`retry`/`dead`) | `dead` rising means a target is down |
| `awap.webhook.dead` | Deliveries that exhausted their budget / hit a permanent error | Page on-call when it increases |
| `awap.webhook.retry_lag_seconds` | Scheduled instant vs. actual claim instant | p95 > 5s means the queue is backlogged: raise `WEBHOOK_RETRY_BATCH_SIZE` / add replicas |

A `WEBHOOK_DELIVERY_DEAD` outbox event is written to the `webhook.delivery.dlq` topic (it matches the
`.*\.dlq` pattern of `DlqConsumer`, which increments `awap.dlq.messages`). Alert on
`rate(awap.webhook.dead[5m]) > 0` and on a `awap.dlq.messages` increase.

### Inspecting DEAD rows

```sh
# Tenant-scoped API (requires INSTANCE_READ; tenant comes from the session)
curl -s -H "Authorization: Bearer $TOKEN" \
  "https://api.example.com/api/v1/webhook-deliveries?status=DEAD&limit=50"
```

```sql
-- Direct inspection as a DBA role (RLS applies to awap_app, so set the tenant first)
SET awap.tenant_id = '<tenant-uuid>';
SELECT id, workflow_instance_id, node_id, attempts, max_attempts, last_status_code,
       left(last_error, 200) AS error, created_at, expires_at
FROM webhook_deliveries
WHERE status = 'DEAD'
ORDER BY created_at DESC;
```

Never select `payload_json` or log it: it may contain personal data. `target_url` may contain a
query string that is already redacted in the API but not in the table.

### Re-queue procedure

1. Identify the root cause (target downtime, wrong allowlist, secret rotation). `403` rows usually
   mean the SSRF guard/allowlist rejected the host, so fix config first.
2. Re-queue the row (keeps the original `idempotency_key`, so the receiver de-duplicates):

```sql
SET awap.tenant_id = '<tenant-uuid>';
UPDATE webhook_deliveries
SET status = 'PENDING', attempts = 0, next_attempt_at = now(), lease_token = NULL,
    lease_until = NULL, updated_at = now()
WHERE id = '<delivery-id>' AND status = 'DEAD';
```

3. The scheduler picks the row up within 5s and performs exactly one attempt per claim. A successful
   retry completes the node via the outbox `NodeCompletedEvent`; another failure returns the row to
   `DEAD` and fails the instance again.
4. If the target is permanently gone, cancel instead of re-queueing (`status = 'CANCELLED'`) and
   cancel the workflow instance through the API.

### Private-network receivers and the SSRF guard

The SSRF guard is fail-closed: loopback, link-local, site-local and any-local targets are rejected on
every attempt, even when the outbound allowlist contains the host. A deployment whose receivers
legitimately live on a private network (for example an internal CRM cluster) can opt those exact
hostnames in with `WEBHOOK_SSRF_TRUSTED_HOSTS` (`awap.webhook.ssrf.trusted-hosts`, comma separated).
Only the named hosts skip the private-range check; the allowlist, HMAC signature and per-attempt
re-check still apply. Keep the value empty in every externally reachable deployment. The local
Compose stack sets it to `fake-webhook` so the combined E2E scenario can deliver to the in-network
target.

### Other operational notes

- Cancelling a workflow instance marks its open deliveries `CANCELLED`; no further attempt is made.
- `expires_at` (default 7 days, `WEBHOOK_RETRY_RETENTION_DAYS`) bounds the queue: expired rows are
  cancelled by the scheduler sweep and can be purged with
  `DELETE FROM webhook_deliveries WHERE expires_at < now() - interval '1 day'`.
- URL, payload, idempotency key and HMAC signing are immutable across retries; SSRF guard and
  allowlist run on every attempt. Never disable them to "unstick" a delivery; use the narrow
  `WEBHOOK_SSRF_TRUSTED_HOSTS` opt-in only for a receiver that really is private.
## O8 — Notification read state, retention and metrics

In-app notifications are acknowledged through `notification_deliveries.read_at` (single-user per
delivery row, see `V46__notification_read_state.sql`). The API surface is:

| Method | Path | Behaviour |
|---|---|---|
| `GET` | `/api/v1/notifications?unreadOnly=true` | Inbox listing, newest first, optional unread filter |
| `GET` | `/api/v1/notifications/unread-count` | Unread badge count (matches the unread listing) |
| `PATCH` | `/api/v1/notifications/{id}/read` | Idempotent acknowledge |
| `PATCH` | `/api/v1/notifications/{id}/unread` | Idempotent restore |

Cross-tenant identifiers and purged rows both return `404`; a missing `INSTANCE_READ` authority
returns `403` and an anonymous call `401`. The transitions are single conditional `UPDATE`
statements (`read_at IS NULL` / `read_at IS NOT NULL`), so concurrent read/unread calls converge on
one state without version conflicts.

### Metrics

| Metric | Type | Tags | Use |
|---|---|---|---|
| `awap.notification.unread.count` | gauge | `tenant` | Last observed unread count per tenant |
| `awap.notification.read.latency` | timer | `operation` (`read`/`unread`), `result` (`changed`/`unchanged`/`not_found`/`error`) | Read/unread latency and outcome mix |
| `awap.notification.read.transitions` | counter | `operation`, `result` | Transition volume, including no-op retries |

PromQL examples:

```promql
# Tenants with a growing unread backlog (candidate for a soft alert).
max by (tenant) (awap_notification_unread_count) > 500
# Share of read calls that were no-ops (client retries / double clicks).
sum(rate(awap_notification_read_transitions_total{operation="read",result="unchanged"}[5m]))
  / sum(rate(awap_notification_read_transitions_total{operation="read"}[5m]))
# p95 read latency.
histogram_quantile(0.95,
  sum(rate(awap_notification_read_latency_seconds_bucket[5m])) by (le, operation))
```

The gauge is published from the last `unreadCount`/transition observation instead of a scrape-time
query: the Prometheus scrape has no tenant context, so a database read under row-level security
would report zero for every tenant.

### Retention

`NotificationDeliveryPurgeScheduler` (03:30 daily) runs two independent windows:

| Window | Property | Default | Deletes |
|---|---|---|---|
| Read | `awap.notification.read-retention-days` / `NOTIFICATION_READ_RETENTION_DAYS` | 30 days | Rows whose `read_at` is older than the cutoff |
| Unread | `awap.notification.unread-retention-days` / `NOTIFICATION_UNREAD_RETENTION_DAYS` | 180 days | Rows that are still unread and whose `created_at` is older than the cutoff |

`NOTIFICATION_RETENTION_DAYS` is kept for compatibility but no longer drives the purge. Because the
scheduler runs without a tenant context, the purge uses the `SECURITY DEFINER` helpers
`awap_purge_read_notifications(cutoff)` and `awap_purge_unread_notifications(cutoff)` with a pinned
`search_path`; a plain `DELETE` as `awap_app` would be filtered to zero rows by RLS. The unread
window must never be configured shorter than the read window — the policy rejects it at startup.

### Rollback and data migration

V46 is additive (`read_at`, `version`, two indexes, two helper functions), so an application
rollback to the previous image keeps working: the old code simply ignores the new columns. Rolling
the schema back requires dropping the functions, the indexes and then `read_at` — that discards all
acknowledgement history, so prefer a restore from a pre-V46 backup when acknowledgement state must
be preserved. Purging can be paused without a deploy by setting both retention windows to a very
large value and restarting the scheduler.

## Notification templates, cache and rendering metrics

Tenant templates live in `notification_templates` (unique per `(tenant_id, template_key, locale)`)
with every saved revision copied to `notification_template_versions`. The `version` column is the
optimistic locking token: a stale `PUT` returns `409`, and concurrent edits never overwrite each
other silently. Locales are canonicalized to `language` or `language-REGION` (for example `en` or
`en-US`), so `en-us` from a client matches the stored `en-US` row. Built-in EN/TR templates are
seeded by `V47__notification_templates.sql` for tenants that exist when the migration runs; new
tenants rely on the code fallback in `NotificationTemplateRenderer`, so a missing row never blocks a
delivery.

Resolution order for a delivery: tenant template for the requested locale → tenant template for
`en` → built-in code default → the raw template key. Archived templates are excluded, which makes
archive a safe rollback to the built-in default. Cached entries live for
`awap.notification.template-cache-ttl-seconds` (default 60s), so a write on another replica is
picked up without a restart; writes on the same replica invalidate the entry immediately.

`awap.notification.template.render.failures` increments for malformed placeholders, unknown
placeholders and invalid variables JSON. `AwapNotificationTemplateRenderFailures` fires when the
5-minute increase is non-zero; the message identifies the template key and locale in the warning
log without echoing template bodies or variables.

| Metric | Type | Tags | Use |
|---|---|---|---|
| `awap.notification.template.cache` | counter | `result` (`hit`/`miss`) | Template cache efficiency |
| `awap.notification.template.render.failures` | counter | – | Placeholder/variable render failures (should stay at 0) |

```promql
# Cache hit ratio (target > 0.9 for steady traffic).
sum(rate(awap_notification_template_cache_total{result="hit"}[5m]))
  / sum(rate(awap_notification_template_cache_total[5m]))
# Any render failure is a template bug; alert on a non-zero rate.
sum(rate(awap_notification_template_render_failures_total[5m])) > 0
```

Template rules enforced by `NotificationTemplateValidator`: placeholders must look like
`{{name}}` (letters, digits, `.`, `_`, `-`), every `{{` needs a `}}`, the body is capped at 1 MiB and
every substituted value is HTML-escaped (`&`, `<`, `>`, `"`, `'`). Preview rejects placeholders the
supplied variables do not cover with `400`.

### Rollback and data migration

V47 is additive (two tables, two indexes). Rolling the application back is safe: the previous
release ignores the new tables and keeps using the code defaults. Rolling the schema back drops the
audit history, so restore from a pre-V47 backup when revisions must be preserved. Editing is guarded
by `INSTANCE_MANAGE`; reads require `INSTANCE_READ`.

## O9 — Deterministic replay (issue #116)

### Scope
`POST /api/v1/workflow-instances/{id}/replay?dryRun=true` folds the instance's ordered
`execution_logs` (`createdAt` then `id` tie-breaker) into an immutable `ReplayState`: instance
state, current node, per-node status, parallel branch token/merge counters and a **redacted** output
summary (length, SHA-256 prefix and JSON key names only — never values). The projection is compared
with the persisted `workflow_instances` and `node_executions` rows. Every run, dry or real, appends
one row to `replay_runs` (tenant, instance, dry-run, result, divergence flag/detail, state hash,
rows, pages, duration, requester); the table is RLS-protected per tenant.

Replay is bounded: `awap.replay.max-rows` (default 100000), `awap.replay.page-size` (default 500,
only one page is held in memory) and `awap.replay.timeout` (default 30s). Exceeding the row cap
returns 413 (`AWAP-ENG-0006`), exceeding the timeout 422 (`AWAP-ENG-0007`) and an unreadable log 503
(`AWAP-ENG-0008`) — all controlled errors, never an OOM.

### External-call suppression
Replay never performs side effects. `WEBHOOK*` and notification actions are folded from recorded
results only; the projector holds no HTTP client, outbox publisher or task service. A webhook
completion without a recorded result is reported as `EXTERNAL_RESULT_MISSING` divergence instead of
being re-invoked. Dry-run writes nothing at all except the audit row (no outbox, instance or node
write).

### Divergence investigation
1. `GET /api/v1/workflow-instances/{id}/logs` and compare against the report's `divergences`.
2. Look at the newest `replay_runs` row for the tenant/instance: `result = DIVERGED`,
   `divergence_detail` lists `TYPE@nodeId` (e.g. `MISSING_NODE_COMPLETION@approval`).
3. Interpret the type: `MISSING_NODE_COMPLETION` = persisted node completed without a log action;
   `UNKNOWN_ACTION` = a newer writer emits an action this deployment does not understand (deploy the
   matching version, never skip it); `MALFORMED_PAYLOAD` = the recorded output is not JSON;
   `OUT_OF_ORDER_LOG` = clock/id collision; `BRANCH_TOKEN_MISMATCH`/`BRANCH_MERGE_MISMATCH` =
   parallel counters disagree with `node_executions`.
4. `AwapReplayDivergence` alert (`awap_replay_divergences_total`) fires on any divergence — treat it
   as an incident, preserve the audit row and the log window, and do not delete log rows.
5. A real (non-dry-run) replay refuses to run on divergence: it returns 409 `AWAP-ENG-0004`, a
   second concurrent replay returns 409 `AWAP-ENG-0005`, and a concurrent instance update fails the
   optimistic version check with the same code.

### Manual republish prohibition
Do **not** "repair" an instance by editing `execution_logs`, `node_executions` or the instance state
by hand, and do not republish the workflow definition to force a replay. Republishing changes the
definition/version the log was written against, destroys the audit trail and can create duplicate
outbox side effects. If the state is irrecoverable, open an incident and follow O4 (restore) or fix
the writer so future logs are complete.

### Rollback
Replay is additive: revert the API/consumer and stop calling the endpoint. `replay_runs` is
append-only and can stay in place (it has no foreign keys into the engine tables); drop it only
through a new Flyway migration, never by hand.

## O10 — Quarantine uploads, promotion and infected files (#118)

Uploads never land in `awap-files` directly. The API issues a presigned PUT to `awap-quarantine`
only, with a maximum TTL of 5 minutes. `FileScanScheduler` streams the object to ClamAV with an
8 KB buffer and walks the `FileRecord` state machine:

```text
QUARANTINED -> SCANNING -> CLEAN -> PROMOTED
                     \-> INFECTED (terminal)
                     \-> SCAN_FAILED -> SCANNING (retry)
```

Download is a presigned GET on `awap-files` **only** for `PROMOTED`. INFECTED returns 403,
`SCAN_FAILED` returns 503, and `QUARANTINED`/`SCANNING`/`CLEAN` return 409.

### Infected file handling

1. Confirm the alert `AwapFileInfected` in Prometheus or inspect
   `awap_file_infected_total` / the `file_scan_audit` table (`event = 'INFECTED'`).
2. The default policy (`FILE_INFECTED_POLICY=DELETE`) deletes the quarantine object. If the policy
   is `RETAIN`, the object stays in `awap-quarantine` under `tenantId/fileId/name` for forensics;
   never copy it to `awap-files`.
3. The file record is terminal `INFECTED`; it is never promoted, and a new upload of the same
   content is scanned again and rejected consistently.
4. To purge a retained sample manually (object-lock governance mode):
   `mc rm --bypass-governance --recursive awap/awap-quarantine/<tenantId>/<fileId>/`
5. Record the incident and do not disable scanning (`CLAMAV_ENABLED`) to "unblock" a file.

### Promotion failure recovery

- `AwapFilePromoteFailures` fires when `awap_file_promote_fail_total` increases.
- A failed copy leaves the record `CLEAN` and the quarantine source intact; the scheduler retries
  on the next tick. A copy that succeeded but whose source delete failed is also retried: the
  deterministic destination key `tenantId/fileId/name` makes the repeated copy idempotent and
  exactly one promoted object exists.
- If the source disappeared but the promoted object exists, the scheduler repairs the record
  (`recovered promotion` audit row) instead of losing it.
- Verify MinIO health (`/minio/health/live`), then inspect:
  `SELECT id, status, scan_attempts, last_scan_error FROM file_records WHERE status IN ('CLEAN','SCAN_FAILED');`
- If a `SCAN_FAILED` record reached `FILE_MAX_SCAN_ATTEMPTS`, fix clamd and re-upload the file;
  the record stays fail-closed (download 503) rather than being served unscanned.

### Bucket configuration

`MinioFileObjectStore` provisions `awap-quarantine` with object lock (governance retention),
versioning and a lifecycle rule (expire quarantine objects after
`FILE_QUARANTINE_RETENTION_DAYS`, abort incomplete multipart uploads after one day). `awap-files`
is versioned with `FILE_PROMOTED_RETENTION_DAYS`. Existing buckets are not recreated; object lock
cannot be enabled in place, so a pre-existing quarantine bucket must be recreated by ops.

## O11 — Notification retries (issue #119)

The Kafka consumer performs only the first provider attempt. It persists the delivery row (plus
`nextAttemptAt`) and returns; no retry ever sleeps inside the consumer transaction. The offset is
committed only after the listener returns, so a database outage re-delivers the record instead of
losing it.

| Setting | Default | Meaning |
|---|---|---|
| `awap.notification.retry-interval-ms` | 5000 | scheduler tick |
| `awap.notification.retry-delays-ms` | 1000,5000,25000 | backoff per failed retry (issue #206) |
| `awap.notification.max-attempts` | 3 | retries after the initial attempt before `FAILED` + dead letter |
| `awap.notification.retry-lease-seconds` | 120 | claim window before another replica may take over |
| `awap.notification.retry-batch-size` | 50 | rows per tick |
| `awap.notification.retry-per-tenant-limit` | 5 | fairness cap per tenant per tick |
| `awap.notification.max-body-bytes` | 262144 | rendered body limit (permanent failure above it) |
| `awap.notification.first-attempt-grace-ms` | 60000 | scheduler waits this long before retrying an in-flight first attempt |
| `awap.notification.retention-days` | 30 | SENT/FAILED audit window |
| `awap.notification.retry-retention-days` | 7 | PENDING/RETRYING purge window |

Operational behaviour:

- **Claiming** uses `awap_claim_notification_retries` (SECURITY DEFINER, pinned `search_path`) with
  `FOR UPDATE SKIP LOCKED` and a per-tenant `row_number()` cap. Concurrent replicas therefore never
  process the same row while a lease is valid.
- **Crash recovery**: if a replica dies after claiming, the lease expires and another replica claims
  the row. A replica that lost its lease cannot write SENT/RETRYING/FAILED because every update is
  guarded by `lease_token` and the retriable status.
- **Retry budget** (issue #206): the shipped policy is one initial provider attempt plus three
  retries. The first failure schedules `last_attempt_at + 1s`, the second `+5s` and the third
  `+25s`; every delay is persisted in `next_attempt_at` and every failure records `last_attempt_at`.
  A wall-clock rollback can never move `next_attempt_at` behind the last attempt.
- **Configuration validation**: delays must be strictly positive and `max-attempts` must be at least
  one. A malformed `NOTIFICATION_RETRY_DELAYS_MS`/`NOTIFICATION_MAX_ATTEMPTS` fails bean creation,
  so a misconfigured replica refuses to start instead of silently retrying forever.
- **Exhaustion**: once the initial attempt plus `max-attempts` retries have failed the row becomes
  `FAILED`, `NOTIFICATION_FAILED` and `NOTIFICATION_DLQ` are written to the outbox and the relay
  publishes to `notification.send.dlq`. The `awap-dlq` consumer counts it and the alerts below
  fire. A retry that is already scheduled after exhaustion is never created.
- **Permanent failures** (unrenderable template, oversized body, missing adapter) are `FAILED`
  immediately with no retry, and are dead-lettered for inspection.
- **Metrics**: `awap.notification.retry.lag` (timer), `awap.notification.retry.claims`,
  `awap.notification.retry.attempts`, `awap.notification.retry.failures`,
  `awap.notification.retry.successes`, `awap.notification.retry.lease.conflicts`,
  `awap.notification.retry.permanent.failures`, `awap.notification.retry.dlq`,
  `awap.notification.retention.purged`.
- **Alerts** (`infra/prometheus/alert-rules.yml`, group `awap-notification-retry`): retry lag p95 >
  60s, any dead-lettered delivery, and elevated lease conflicts.

Manual recovery: inspect `notification.send.dlq` for the poison payload, then either fix the
template/provider and reset the row (`UPDATE notification_deliveries SET status='RETRYING',
next_attempt_at=now(), lease_until=NULL, lease_token=NULL WHERE id=...`) or leave it `FAILED`.
Rollback: the scheduler is additive; set `NOTIFICATION_RETRY_SCHEDULER_ENABLED=false` to stop the
retry loop, and revert V42 only after the migration has been released (destructive rollback drops
the retry columns).

### Transport failures (issue #204)

The adapters classify provider errors before they reach this retry loop:

- **Permanent** (4xx, SMTP auth failure, hard bounce, complaint, malformed recipient) — the row is
  `FAILED` immediately and dead-lettered; retrying cannot succeed.
- **Retryable** (timeout, 5xx, IO) — the row is scheduled here and the first attempt is bounded by
  `awap.notification.providers.*.timeout-ms`.

`awap.notification.suppressed{channel,reason}` counts deliveries dropped because the recipient is on
the suppression list. A bounce/complaint inserts the recipient into `notification_suppressions`;
inspect it before deleting a row (only after a verified fix or re-consent):

```sql
SET awap.tenant_id = '<tenant-uuid>';
SELECT channel, recipient, reason, created_at
FROM notification_suppressions
ORDER BY created_at DESC;
```

`notification_deliveries.provider_message_id` stores the provider id returned by SMTP/HTTP, which is
what the provider's bounce feed references. Configuration, payloads and secret handling are
documented in [notification-providers.md](notification-providers.md).

### Dead letters and safe replay (issue #205)

`NOTIFICATION_FAILED` and `NOTIFICATION_DLQ` are published to **`notification.send.dlq`** (the
delivery request stays on `notification.send`). The topic matches the anchored `*.dlq` pattern, so
`DlqConsumer` records it:

| Signal | Meaning |
|---|---|
| `awap.dlq.messages{topic="notification.send.dlq"}` | dead letters consumed (the alert uses this) |
| `awap.dlq.quarantined{topic="notification.send.dlq"}` | payloads that could not be parsed |
| `awap.dlq.duplicates{topic="notification.send.dlq"}` | redelivered offsets (idempotent skip) |
| `awap.notification.retry.dlq` | deliveries that exhausted retries or failed permanently |

`AwapNotificationDlqGrowth` fires only above **3 records in 15 minutes held for 10 minutes**, so a
single transient failure never pages anyone.

Every record carries the correlation fields the producer wrote: `deliveryId` (also the Kafka record
key), `dedupeKey`, `channel`, `attempts`, `reason`, `lastError`. The consumer logs them with the
record's own `topic`/`partition`/`offset`, and never republishes (a poison record is quarantined,
not rethrown), so the DLQ cannot loop.

Inspect a dead letter:

```sh
kubectl -n awap exec -it kafka-0 -- kafka-console-consumer.sh \
  --bootstrap-server localhost:9092 --topic notification.send.dlq --from-beginning \
  --property print.key=true --max-messages 10
```

Export it as JSON lines (`{"topic","partition","offset","key","value"}`) and export the delivery
rows the payloads reference, then rehearse with the replay tool:

```sh
# 1. Export the DLQ records to dlq.jsonl and the delivery rows to rows.json
#    (rows: [{"id": "<deliveryId>", "status": "FAILED", "providerMessageId": null}], one per record).
# 2. Dry run - prints the plan and writes nothing.
node scripts/notification-dlq-replay.mjs --export dlq.jsonl --delivery-rows rows.json \
  --out replay.jsonl --dry-run

# 3. Replay for real: one `notification.send` command per safe record plus a ledger entry.
node scripts/notification-dlq-replay.mjs --export dlq.jsonl --delivery-rows rows.json \
  --out replay.jsonl --ledger replay.jsonl.ledger.jsonl
```

The tool suppresses, and never resends:

- a record that is not on `notification.send.dlq`;
- a payload that is not a JSON object, or a record without a delivery id (written to
  `replay.jsonl.quarantine.jsonl`, exit code stays 0 so the rest of the batch continues);
- a delivery row that is `SENT` or already has `providerMessageId` (already delivered);
- a missing delivery row, or an unexpected status;
- a record it already replayed (the ledger holds a SHA-256 idempotency key of
  `deliveryId:dedupeKey`), so re-running the command cannot double-send.

Feed `replay.jsonl` back through the producer path (or the outbox) only after the root cause is
fixed: a dead letter is usually an unrenderable template, an oversized body, a permanent provider
rejection or an exhausted retry budget. A suppressed/bounced recipient stays suppressed - clear the
`notification_suppressions` row deliberately only after a verified fix or re-consent.

## O12 — Notification de-duplication (TTL + business key)

Every delivery row carries `dedupe_expires_at`. The `(tenant_id, dedupe_key)` unique constraint only
rejects a duplicate while that window is active; a terminal row whose window closed is renamed to an
archival key by the `awap_notification_dedupe_guard` trigger, and a new delivery may be written.

Key policy (`DedupePolicy`):

| Policy | Event types | Key material |
|---|---|---|
| `TRANSACTIONAL` | `WORKFLOW_*`, `TASK_*`, `APPROVAL_*`, `FORM_*`, `NOTIFICATION_REQUESTED`, unknown | tenant + channel + recipient + template + business key (or payload hash when absent) |
| `PERIODIC` | `TASK_ESCALATED`, `TASK_REMINDER`, `SLA_BREACH`, `SLA_WARNING`, `DAILY_DIGEST`, `WEEKLY_DIGEST` | tenant + channel + recipient + template + fixed periodic sentinel |

The key is always a 64-character SHA-256 hex digest, so no producer can bloat the unique index. An
explicit `dedupeKey` is hashed together with the tenant; a `businessKey` (workflow instance, task,
approval or form id) supplied by the producer wins over the payload fallback.

Configuration:

- `awap.notification.dedupe-window-seconds` (env `NOTIFICATION_DEDUPE_WINDOW_SECONDS`, default `3600`).
- `awap.notification.dedupe-template-windows.<template>` optional per-template override. Non-positive
  values and unknown template keys fail application startup (misconfiguration is not silent).

Operations:

- `awap_notification_dedupe_suppressed_total{policy,template,reason}` (`awap.notification.dedupe.suppressed`)
  counts suppressed repeats; a sudden drop combined with a send spike indicates the window is too
  short or `dedupe_expires_at` is not being set.
- Purge (`awap_purge_notification_deliveries`) only removes terminal rows whose audit window **and**
  dedupe window have closed, so retention can never make an active key reusable.
- Rollback: the migration is additive (new nullable-then-backfilled column, new trigger and a
  `CREATE OR REPLACE` purge function). Rolling the application back keeps the columns; dedupe falls
  back to the old 30-day behaviour only if the trigger is dropped, so do not drop it during a
  rolling deploy.

## O13 — Outbox claim reconciliation (#121)

Since V44 a claim is a **lease**, not a publication: the relay sets `claimed_at` + `claim_token` and
leaves `published = false`, sends to Kafka, and only then sets `published = true` with `published_at`
and clears the claim. A crash between the claim and the send therefore leaves a recoverable row
instead of a silently lost event.

**Configuration** ([`application.yml`](../backend/identity/src/main/resources/application.yml)):

| Property | Default | Meaning |
|---|---|---|
| `awap.outbox.claim-lease` | `60s` | Lease length. Must stay longer than the relay's 10s send timeout; the application refuses to start otherwise. |
| `awap.outbox.max-publish-attempts` | `5` | After this many failures the row is quarantined (no longer leased, reported loudly). |
| `awap.outbox.reconciliation.interval-ms` | `60000` | Reconciliation cadence. |
| `awap.outbox.reconciliation.batch-size` | `1000` | Rows handled per reconciliation run. |

**Metrics / alerts** ([`alert-rules.yml`](../infra/prometheus/alert-rules.yml)):

- `awap_outbox_stuck_total{reason="stale_claim"}` — increment once per claim released by reconciliation.
- `awap_outbox_stuck_total{reason="legacy_published_without_timestamp"}` — legacy rows seen in a run.
- `awap_outbox_claim_age_seconds{_sum,_count,_max}` — age of the released claim.
- `awap_outbox_publish_failures_total{reason}` — `send_failed`, `corrupted_payload`, `claim_lost`.
- `awap_outbox_exhausted` — quarantined rows needing operator action.
- `awap_outbox_reconciliation_failures` — consecutive failed reconciliation runs (the schedule keeps running).

### A stale claim appeared (`reason="stale_claim"`)

1. Confirm the relay pods are healthy; a restart or OOM kill inside the send window is the usual cause.
   Reconciliation re-queues the row automatically, and the idempotent producer plus the `aggregate_id`
   record key keep the republish safe.
2. If the counter keeps rising, check `awap_outbox_publish_failures_total{reason="send_failed"}` and
   the broker health before tuning the lease.

### Legacy rows: `published = true` without `published_at`

These are rows stranded by the pre-V44 relay. The scheduler reports them and **never** republishes
them, because a blind replay can duplicate a business transaction that did reach Kafka.

```sql
SELECT id, tenant_id, event_type, created_at, publish_attempts
FROM outbox_events
WHERE published = true AND published_at IS NULL
ORDER BY created_at;
```

1. Check the Kafka topic for the `aggregate_id` key (the key equals `outbox_events.aggregate_id`) and
   the event payload before acting.
2. If the record **is** in Kafka: close the row without republishing, and record the audit note in the
   incident ticket.
   ```sql
   UPDATE outbox_events
   SET published_at = now()
   WHERE id = '<id>' AND published = true AND published_at IS NULL;
   ```
3. If the record is **missing**: re-queue it for the relay (the send is idempotent, so a duplicate is
   harmless for the broker) and keep the audit trail in the ticket.
   ```sql
   UPDATE outbox_events
   SET published = false, published_at = NULL, claimed_at = NULL, claim_token = NULL
   WHERE id = '<id>' AND published = true AND published_at IS NULL;
   ```
4. Do this **before** the retention purge (default `OUTBOX_RETENTION_DAYS=7`) removes the row.

### Quarantined rows (`awap_outbox_exhausted > 0`)

```sql
SELECT id, tenant_id, event_type, publish_attempts, created_at
FROM outbox_events
WHERE published = false AND publish_attempts >= 5
ORDER BY created_at;
```

Inspect `payload_json`; a corrupted payload is the usual cause (the relay flags it and stops retrying
after `awap.outbox.max-publish-attempts`). Fix or archive the row, then reset the counter:

```sql
UPDATE outbox_events SET publish_attempts = 0 WHERE id = '<id>' AND published = false;
```

### Rollback

The V44 columns are additive and nullable (except `publish_attempts DEFAULT 0`), so a rollback is a
redeploy of the previous image — **do not drop the columns** in production: the previous release
ignores them. Releasing every lease before shutting down avoids waiting for the lease to expire:

```sql
UPDATE outbox_events SET claimed_at = NULL, claim_token = NULL WHERE published = false;
```

## O14 — Outbox relay mode and the JPA fallback (#122)

> O7 is reserved for outbox claim reconciliation; this section is referenced as "runbook O14" from
> the code (`OutboxRelayConfigurationGuard`, `JpaOutboxRelaySource`, the health indicator and
> `application.yml`).

The relay has exactly two paths, selected by `awap.outbox.datasource.enabled`
(`OUTBOX_SEPARATE_POOL`):

| Mode | Selection | How it reads the outbox | Safe in production |
|---|---|---|---|
| `jdbc` | `OUTBOX_SEPARATE_POOL=true` (**default**) | Dedicated Hikari pool (`awap.outbox.datasource.name`, default `awap-outbox-relay`) calling the V37 `SECURITY DEFINER` claim/release functions. They run as the migration owner with a pinned `search_path`, so the relay sees every tenant even though `awap_app` is bound by `FORCE ROW LEVEL SECURITY`. | **Yes** |
| `jpa` | `OUTBOX_SEPARATE_POOL=false` | The shared request-serving pool through Spring Data JPA. The relay has **no tenant context**, so `current_setting('awap.tenant_id', true)` is null and the RLS policies filter every `outbox_events` row out. | **No — dev/test only** |

Both paths run through the same `OutboxRelaySource` contract and the same publish loop, so the
failure accounting and the observability below are identical.

### Fallback restriction

`OUTBOX_SEPARATE_POOL=false` used to be a silent trap: on PostgreSQL with RLS the claim query
returned nothing and event delivery simply stopped, with no error and no metric.

- **prod / staging:** the application refuses to start. `OutboxRelayConfigurationGuard` throws a
  bean-creation error naming the property, the profiles and the RLS cause. There is no override; the
  dedicated pool is the only supported production configuration.
- **dev / test / no profile:** the fallback is allowed (single-connection databases without RLS
  policies are the normal case) and a `WARN` line states the restriction. The `outboxRelay` health
  component also reports `rlsSafe=false`.
- A malformed value (`OUTBOX_SEPARATE_POOL=yes`) or an invalid pool name
  (`awap.outbox.datasource.name` must match `[a-z][a-z0-9-]{0,62}`) fails startup in every profile,
  so a typo cannot select an unexpected path.

If you need the fallback on a PostgreSQL database that has RLS enabled (for example a shared dev
environment), scope the connection to a tenant or, better, leave the dedicated pool on: it is a
separate two-to-four connection pool and does not steal capacity from requests.

### Observability

- `GET /actuator/health` → component `outboxRelay`:
  - `UNKNOWN` until the relay completed its first run (a fresh instance has not proven anything),
  - `UP` while the last run published without a failure,
  - `DOWN` as soon as a claim or a Kafka send fails; the next clean run clears it.
  Details: `mode` (`jdbc`/`jpa`), `relayDatasource`, `rlsSafe`, `lastSuccessfulPublish`
  (`none` before the first publish), `lastRun`, `publishedEvents`, `consecutiveFailures`,
  `lastFailureReason`, `failure` timestamp and, for the fallback, a `warning`.
- `awap_outbox_relay_mode{mode="jdbc"|"jpa"}` — 1/0 gauge, both series always present. A dashboard
  or alert can use `awap_outbox_relay_mode{mode="jpa"} == 1`; in prod that expression must never
  match.
- `awap_outbox_publish_failures_total{mode,reason}` — `reason="send_failed"` (Kafka rejected or timed
  out, the claim was released for a retry) or `reason="claim_failed"` (the claim query itself failed,
  for example the pool or the database is down).

### Triage: `outboxRelay` is DOWN

1. Read the details: `mode`, `lastFailureReason` and `lastSuccessfulPublish`. A stale
   `lastSuccessfulPublish` with `mode="jpa"` in a PostgreSQL environment means RLS is hiding the rows.
2. `reason="send_failed"`: check the broker (`KAFKA_BOOTSTRAP_SERVERS`, topic health) and
   `awap_outbox_publish_failures_total{mode,reason="send_failed"}`. The rows stay unpublished and are
   retried on the next tick, so no event is lost while the broker is unreachable.
3. `reason="claim_failed"`: check the outbox pool saturation (`hikaricp_connections` for
   `awap-outbox-relay`) and database availability.
4. If the health component reports `rlsSafe=false` in a production environment, the deployment is
   misconfigured even if the pod started: set `OUTBOX_SEPARATE_POOL=true`, restart and confirm
   `awap_outbox_relay_mode{mode="jdbc"} == 1`.
5. Confirm the fix by checking that `lastSuccessfulPublish` advances and the component returns `UP`.

### Rollback

This change adds no migration and no schema element. Rolling back is a redeploy of the previous
image (`kubectl rollout undo`); the previous release ignores `awap.outbox.datasource.name`,
`awap.outbox.relay-interval-ms` and `awap.outbox.relay-initial-delay-ms` and falls back to the
hardcoded pool name and five second cadence. The relay mode metric and the health component simply
disappear from the actuator output.

When rolling back a production incident caused by the fallback, keep the guard in place and fix the
configuration instead: `OUTBOX_SEPARATE_POOL=true` is the documented, RLS-safe path.

## O15 — Legacy awap.dlq dual-consume and removal (#123)

The DLQ listener consumes every `<source>.dlq` topic and, for one release, the legacy `awap.dlq`
topic as well. Older deployments that still publish to `awap.dlq` are therefore no longer invisible.
The subscription pattern is anchored, so unrelated topics such as `not-a-dlq-topic` never match.

- Flag: `awap.kafka.legacy-dlq-enabled` (`KAFKA_LEGACY_DLQ_ENABLED`), default `true`.
- Legacy topic: `awap.kafka.legacy-dlq-topic` (`KAFKA_LEGACY_DLQ_TOPIC`), default `awap.dlq`.
- Metrics: `awap_dlq_messages_total{topic,legacy}` (bounded `topic` values, unknown DLQ topics are
  folded into `other`), `awap_dlq_legacy_messages_total`, `awap_dlq_quarantined_total{topic}` and
  `awap_dlq_duplicates_total{topic}`. Alerts: `AwapLegacyDlqMessages`,
  `AwapDlqQuarantine` and the existing backlog warnings.
- The handler is idempotent (per topic-partition offset) and has no producer dependency: a
  dead-letter record is never republished to its source topic or to another `.dlq` topic.
- Malformed payloads (blank, or JSON that cannot be parsed) are appended to
  `awap.kafka.dlq-quarantine-path` (`DLQ_QUARANTINE_PATH`, default
  `target/dlq-quarantine/legacy-dlq-quarantine.jsonl`) and counted; the listener keeps running.
- Large backlogs are drained with `awap.kafka.max-poll-records` (`KAFKA_MAX_POLL_RECORDS`, default
  50), and consumer reconnect backoff keeps the listener retrying when Kafka is unavailable at
  startup.

### Copying the legacy backlog

Build the jar, dry-run, then run twice. The checkpoint makes the second run a no-op:

```sh
backend/mvnw -B -pl identity -am -DskipTests package
scripts/dlq-legacy-copy.sh --dry-run --bootstrap-servers=localhost:9092
scripts/dlq-legacy-copy.sh --bootstrap-servers=localhost:9092
scripts/dlq-legacy-copy.sh --bootstrap-servers=localhost:9092
```

The script copies each source record to `<original-topic>.dlq` when the
`kafka_dlt-original-topic`/`x-original-topic` header is present, and to `awap.legacy.dlq` otherwise.
It never writes to `awap.dlq`. The checkpoint (default
`target/legacy-dlq-copy-state.properties`) stores the highest copied offset per partition; it is
written only after `producer.flush()`, so an interrupted run loses nothing (at worst it recopies the
current batch, which the idempotent handler tolerates). `--max-messages` bounds one invocation.

### Deprecation window and removal step

- Window: the dual-consume flag stays `true` for one release (the release containing issue #123 and
  the following patch/minor). Do not set it to `false` on a half-migrated environment.
- Before removal, run `scripts/dlq-legacy-copy.sh` to drain the backlog and confirm
  `increase(awap_dlq_legacy_messages_total[7d]) == 0` for at least 14 days.
- Removal PR (one release later): set `KAFKA_LEGACY_DLQ_ENABLED=false` in staging, verify the
  per-topic DLQ path still consumes and counts, then delete `DlqTopicSubscription`, the
  `awap.kafka.legacy-dlq-*` properties and the legacy-specific runbook steps. No database migration
  is involved, so rollback is simply re-enabling the flag in the previous image.
- Do not delete the `awap.dlq` Kafka topic until the retention window of the oldest supported
  deployment has passed.

## O16 — Analytics OpenSearch sink (#124)

**PostgreSQL remains authoritative.** Day-level aggregates in `analytics_aggregates` are written in
the same transaction as the business operation and power the dashboard and tenant reports. The
OpenSearch sink mirrors sanitized raw events for ad-hoc analysis; losing an event there is an
analytics fidelity issue, never a data-integrity issue. This is why an OpenSearch outage must not
block workflow execution and the health indicator reports `DEGRADED` rather than `DOWN`.

### Provisioning

Startup provisioning is idempotent (PUT, 409 treated as already provisioned) and uses the files in
`backend/identity/src/main/resources/opensearch/`:

- `awap-analytics-ism-policy.json` — ISM policy `awap-analytics-ism`: hot → warm at
  `OPENSEARCH_ANALYTICS_ILM_HOT_DAYS` (7d), delete at `OPENSEARCH_ANALYTICS_ILM_DELETE_DAYS`
  (180d). `OPENSEARCH_ANALYTICS_ILM_WARM_DAYS` (30d) documents the warm-phase budget.
- `awap-analytics-index-template.json` — `awap-analytics-template`, `dynamic: strict`, keyword
  mappings for `tenantId`/`eventType`/`workflowInstanceId`/`taskId`, `long` for `durationMs`, `date`
  for `timestamp`, and the ISM policy id.
- `awap-analytics-dlq-template.json` — dead-letter template (`awap-analytics-dlq-*`), higher
  priority than the main template so dead-letter documents are not rejected by strict mappings.

Deploying with an older OpenSearch that has not yet picked up the policy is harmless: ISM attaches
new indices through the template/`ism_template` and reconciles within its coordinator interval
(5s in the bundled 2.19 image, 10m sweep by default for existing indices).

### Sink behaviour

- Writes are buffered in a bounded queue (`OPENSEARCH_ANALYTICS_QUEUE_CAPACITY`, 1000) and sent as
  one `_bulk` request when `OPENSEARCH_ANALYTICS_BATCH_SIZE` (100) is reached, or as a deterministic
  single-document upsert for low volume. Deterministic `_id`s make retries idempotent.
- Retryable failures (429/5xx/timeouts) use `OPENSEARCH_ANALYTICS_RETRY_DELAYS_MS` (1s/5s/25s) up to
  `OPENSEARCH_ANALYTICS_MAX_ATTEMPTS` (4). Exhausted retries increment the failure/drop metrics.
- The circuit breaker opens after `OPENSEARCH_ANALYTICS_BREAKER_THRESHOLD` (5) consecutive failures,
  sheds writes for `OPENSEARCH_ANALYTICS_BREAKER_OPEN_MS` (30s), then half-opens with one probe.
- Mapping conflicts and malformed documents go once to `awap-analytics-dlq-YYYY.MM.dd`; they are
  never retried. Mapping conflicts normally mean a schema change was deployed without a template
  update.
- The PII allowlist reduces every document to `tenantId`, `eventType`, `workflowInstanceId`,
  `taskId`, `durationMs` and `timestamp`; nested objects are dropped and PII-looking values are
  masked before either the main or dead-letter write.

### Metrics, health and alerts

Micrometer exports `awap.analytics.sink.events{outcome=success|failure}`,
`awap.analytics.sink.dropped{reason=queue_overflow|circuit_open|retries_exhausted}`,
`awap.analytics.sink.dead_letter{reason=mapping_conflict|malformed|rejected}`,
`awap.analytics.sink.retries{reason=http_429|http_503|timeout|io_error}`,
`awap.analytics.sink.queue.depth`, `awap.analytics.sink.circuit.open` and
`awap.analytics.sink.provisioning{component,outcome}`.

Health endpoint: `GET /actuator/health` includes `openSearchAnalyticsSink` with `circuitState` and
`queueDepth`; it is `DEGRADED` while the circuit is open. Alerts live in
[`alert-rules.yml`](../infra/prometheus/alert-rules.yml) under `awap-analytics-sink`
(drops, dead letters, queue depth > 500, circuit open).

### Rollback

Set `OPENSEARCH_ENABLED=false` and restart; the no-op sink takes over and PostgreSQL aggregates keep
serving. Deleting the templates/policy is optional and only affects future indices. Raw event data
follows ISM deletion at 180 days; a tenant deletion does not remove its historical analytics events
early — retention is time-based and documented in the compliance inventory.

## O17 — Tenant usage metering and quotas (#125)

**Model.** `usage_counters` holds one row per `(tenant_id, day, metric)`; `day` is always the UTC
calendar day. `usage_events` is the idempotency ledger whose primary key is the per-event key, so
an HTTP retry or a redelivered Kafka record cannot double count. Metric keys are a bounded enum
(`workflow_executions`, `task_decisions`, `ai_calls`, `document_bytes`, `active_users`,
`api_requests`); never add a free-form key because the value is used as a Prometheus label.
`tenant_usage_limits` carries per-tenant daily overrides; missing rows fall back to the documented
enum defaults (workflow 1000/day, task decisions 10000/day, AI calls 1000/day, document bytes 5 GiB,
active users 100, API requests 1 000 000).

**Write path.** `awap_usage_record_event` inserts the event key and conditionally updates the
counter in one statement. The `UPDATE … WHERE value + delta <= limit` predicate is re-evaluated
after the row-lock wait, so N concurrent attempts at the boundary admit exactly `limit` increments.
Rejected attempts roll their ledger row back. Synchronous hooks (workflow start, task decision,
document version, tenant-aware AI call) and the `analytics.events` consumer share the same
deterministic key (`usage:workflow-started:<instanceId>`, `usage:task-decision:<taskId>`, …).

**Failure policy.** Observational metering (task decisions, document bytes) is **fail-open**: a
metering outage increments `awap.usage.metering.failures` and the business operation proceeds.
Quota-enforcing metering (workflow start, AI call) is **fail-closed** by default and returns
`503 AWAP-IDN-0008`; set `USAGE_METERING_FAIL_OPEN=true` to prefer availability over strict quota.
A genuine limit breach always returns `429 AWAP-IDN-0006` with the metric and limit in `detail`.

**API.** `GET /api/v1/tenants/{id}/usage?from=&to=&metric=` returns per-day values, the effective
limit and the remaining quota. Omitting the window defaults to the last 30 UTC days. Unknown metric
keys return `400 AWAP-IDN-0007`; a soft-deleted or unknown tenant returns `404`.

**Reconciliation and retention.** `awap.usage.reconciliation-cron` (default `0 20 2 * * *`) recomputes
the last three UTC days from `usage_events`, repairs drift and exports
`awap.usage.reconciliation.drift{metric}` / `awap.usage.reconciliation.runs{outcome}`.
`awap.usage.retention-cron` (default `0 40 3 * * *`) moves counters older than
`USAGE_RETENTION_DAYS` (400) and all counters of soft-deleted tenants to `usage_counter_archive`,
then deletes the live rows and their raw events. Archive rows are kept for audit and reporting.

**Metrics and alerts.** Micrometer exports `awap.usage.increments{metric}`,
`awap.usage.quota.near_limit{metric}` (≥80% of the daily limit), `awap.usage.quota.exceeded{metric}`
(rejected request), `awap.usage.metering.failures{metric}`, `awap.usage.archived` and the
reconciliation series above. Prometheus alerts live in `alert-rules.yml` under `awap-usage`.

**Rollback.** The feature is additive and the read API is independent of the write hooks. To disable
enforcement without losing telemetry, set `USAGE_METERING_FAIL_OPEN=true`; to stop metering
entirely, remove the hooks in a follow-up release and keep the tables (they are read-only then).
V45 does not alter existing tables, so no data migration or down-migration is required.

## O18 — Saga compensation (issue #133)

**Purpose.** `saga_instances` / `saga_steps` make the workflow engine the coordinator for
multi-step external integrations. A `WEBHOOK` node with a `compensation` block, and every
SUB_PROCESS child that completed successfully, becomes a saga step. If a later node fails, the
engine walks the steps in reverse `step_order` and executes their compensations.

**Automatic flow.** Workflow failure moves the saga `RUNNING -> COMPENSATING`; each successful
compensation becomes `COMPENSATED`; the saga ends `COMPENSATED`. A compensation that exhausts
`maxAttempts` becomes `DLQ`, the saga becomes `FAILED`, and a `SAGA_COMPENSATION_DLQ` outbox event
is published to `workflow.saga.events.dlq` (consumed by the normal per-topic DLQ listener).

**Crash recovery.** The scheduler claims `COMPENSATING` sagas through
`awap_claim_saga_compensations` (`FOR UPDATE SKIP LOCKED`, lease token, cross-tenant). A stale lease
is taken over after `awap.saga.lease-seconds` (default 30); the first uncompensated step is resumed.
The scheduler is disabled when `awap.saga.scheduler-enabled=false` and can then be driven by the
manual API.

**Manual intervention.**
- Inspect: `GET /api/v1/workflow-instances/{id}/saga` (`INSTANCE_READ`).
- Resume all dead-lettered steps: `POST /api/v1/workflow-instances/{id}/saga/compensate`
  (`INSTANCE_MANAGE`) after the ERP/CRM endpoint is healthy.
- Retry one step: `POST /api/v1/workflow-instances/{id}/saga/steps/{stepId}/retry`. Reverse order is
  enforced (`409 AWAP-ENG-0015`).
- Cross-tenant access returns `404 AWAP-ENG-0013`; a saga with no recorded step produces the same
  404, so tenants cannot distinguish "missing" from "someone else's".

**Tuning.** Per-step values live in the node's `compensation` block (`maxAttempts`, `retryBackoffMs`,
`timeoutSeconds`). Defaults are `SAGA_MAX_ATTEMPTS` (3), `SAGA_RETRY_BACKOFF_MS` (1000) and
`SAGA_TIMEOUT_SECONDS` (30). The scheduler uses `SAGA_SCHEDULER_INTERVAL_MS`, `SAGA_LEASE_SECONDS`
and `SAGA_BATCH_SIZE`.

**Alerts.** `AwapSagaCompensationFailures` (critical, any failed step) and
`AwapSagaCompensationRetriesHigh` (warning, retry storm). Metrics: `awap.saga.steps{outcome}`,
`awap.saga.compensation.retries`, `awap.saga.duration{status}`.

**Rollback.** The feature is additive (V49 creates new tables, policies and one function). Keep the
tables but set `SAGA_SCHEDULER_ENABLED=false` and stop sending `compensation` blocks; existing
`FAILED` sagas remain inspectable and can be finished manually. No down-migration is required.

## O19 — Edge condition editing and expression validation (issue #134)

**Purpose.** The workflow designer edits transition conditions on React Flow edges and validates
them through `POST /api/v1/workflow-definitions/validate-expression` before a draft is saved. The
endpoint is a dry run: it parses the SpEL expression with the same sandbox and denylist used at
runtime (`T(...)`, `new`, `System`, `Runtime`, `ProcessBuilder`, `ClassLoader`, `reflect`, `exec`)
and returns `{ valid, errors: [{ field: "expression", message }] }`; it never persists a definition.

**Behaviour to expect.**
- A blank or whitespace-only condition is valid and means an unconditional transition.
- Expressions longer than `SpelExpressionService.MAX_EXPRESSION_LENGTH` (2000) are rejected before
  parsing with a dedicated message, so the designer cannot freeze the browser or the parser.
- Forbidden patterns and parse errors produce one field-level error that the edge inspector renders
  inline (`role="alert"`); the Save button stays blocked while any edge is invalid and the save path
  re-validates every condition with the backend before calling `createWorkflowDefinition`.
- Edge `data.condition` is serialized verbatim to the transition `condition`; reload, copy/paste and
  round-trip serialization keep the exact text. Blank conditions are omitted from the JSON.

**Failure triage.**
- `401`/`403`: the caller is not an authenticated tenant user with `WORKFLOW_CREATE`. The designer
  shows the generic auth error and does not save.
- Network failure or 5xx from the validator: the inspector shows "Validation failed. Retry." and the
  save call is refused until a successful validation, preventing an unvalidated graph from being
  persisted.
- Invalid conditions after a backend deploy: `awap_workflow_expression_validations_total{outcome}`
  rising for `outcome="invalid"` signals a builder/autocomplete or contract regression.

**Metrics, logs and alerts.** Counter `awap.workflow.expression.validations{outcome=valid|invalid}`
(see [`observability-metrics.md`](observability-metrics.md)). `AwapWorkflowExpressionValidationFailures`
(warning, more than 20 invalid validations in 15 minutes for 10 minutes) signals a builder,
autocomplete or validation-contract regression. Validation failures are returned to the caller;
there is no server-side stack trace for expected validation errors.

**Rollback.** This is additive and data-compatible: previous definitions already carry an optional
`condition` on the transition. To disable the UI, stop linking to the designer editor; the backend
continues to validate transition conditions on create. No migration or down-script is required.

## O20 — Live document scan status streams (issue #135)

**Purpose.** The documents screen no longer waits for a manual refresh to learn whether an upload
became downloadable. The backend publishes every `FileScanStatus` transition to an in-process,
tenant-keyed bus; `DocumentScanSseService` fans the events out over Server-Sent Events and the
frontend `useDocumentScanStatus` hook updates the cached rows in place.

**Endpoints and event contract.**
- `GET /api/v1/documents/events` streams every scan update for the caller's tenant.
- `GET /api/v1/documents/{fileId}/events` performs an ownership check before opening the stream; a
  foreign or unknown id returns 404 and never exposes the filename.
- The stream starts with a snapshot of current statuses (`QUARANTINED`, `SCANNING`, `CLEAN`,
  `PROMOTED`, `INFECTED`, `SCAN_FAILED`) so a reconnect cannot miss a transition. Each event is
  named `scan-status` and carries `{ tenantId, fileId, name, status, detail, occurredAt }`.
- `Cache-Control: no-cache, no-transform`, `X-Accel-Buffering: no` and a 15-second SSE comment
  heartbeat keep proxies from buffering the stream. Streams close after the idle timeout
  (`DOCUMENT_SSE_TIMEOUT_MS`, default 30 minutes) and the client reconnects with exponential
  backoff, then falls back to polling `GET /api/v1/documents`.
- A deleted document emits `document-deleted`; tenant-wide streams keep running and remove the row,
  while the matching per-file stream completes cleanly after the event.

**Failure triage.**
- `401`: the JWT/session is gone; the hook's polling fallback calls an authenticated endpoint which
  redirects to login. The stream itself is closed by the browser on the failed reconnects.
- Repeated disconnects or an alert on `awap_document_sse_connections`: check the proxy idle timeout
  and `X-Accel-Buffering`, then look for clients that keep many tabs open (the visibility API closes
  streams in hidden tabs).
- `429` on connect: the caller exceeded `DOCUMENT_SSE_MAX_CONNECTIONS_PER_USER` (default 5). Close
  other tabs or raise the limit for trusted automation.
- Missing rows: the client ignores events for unknown file ids (a document deleted during a scan);
  the next list/poll reconciles the table.
- A slow or stalled client cannot block the scan scheduler: fan-out uses a bounded executor and
  drops deliveries when the queue is saturated; the polling fallback recovers the current state.

**Metrics, logs and alerts.** `awap_document_sse_connections` (gauge), `awap_document_sse_connected_total`,
`awap_document_sse_disconnected_total`, `awap_document_sse_events_total` and
`awap_document_scan_status_latency_seconds` are listed in [`observability-metrics.md`](observability-metrics.md).
`AwapDocumentSseConnectionsHigh` (warning, more than 900 open streams for 10 minutes) is the
capacity signal. Subscriber failures and dropped fan-out events are logged with the file id.

**Rollback.** The feature is additive: remove the events links/UI or stop subscribing on the
frontend, and the existing list/download contract (now including `scanStatus`, `scanError`, `name`
and `downloadable`) keeps working. No migration is required; the bus and streams are in-memory and
disappear with the process.

## O21 — Trivy regression signal (issue #162)

**Purpose.** The `Vulnerability Scan` CI job is the regression alarm for the dependency
surface, including the Jackson override in ADR-0005. Issue #162 chose a CI-only signal instead of a
Grafana/Prometheus dashboard because Trivy runs in GitHub Actions and has no Prometheus scrape
target; the decision and alternatives are in
[ADR-0005](adr/0005-jackson-bom-override.md#trivy-regression-signal-issue-162).

**Scan inputs.** Maven is scanned through the aggregate CycloneDX SBOM
(`backend/target/bom.json`), not through `pom.xml`: the static pom parser cannot resolve the Spring
Boot BOM imports and reported `jackson-databind 2.19.1` for a build that resolves `2.21.7`. The
filesystem scan skips `**/pom.xml` and covers everything else (for example `ai-layer/uv.lock`); the
two reports are merged into `trivy-results.json` before the gate runs.

**Where the signal appears.**

| Surface | Contents |
|---|---|
| Job summary (`$GITHUB_STEP_SUMMARY`) | Result, gate severities, CVE counts by CRITICAL/HIGH/MEDIUM/LOW/UNKNOWN, fixable counts and the gated findings |
| Annotations | One `::error` per gated finding, pointing at the manifest/lockfile |
| Artifact | `trivy-report` / `trivy-results.json` (SBOM + filesystem merged), retained 30 days |
| Tracking issue | Opened or updated after two consecutive failing `main` runs; closed by the first green `main` run |

**When the alarm fires.**
1. The gate fails when the scan contains a `CRITICAL` or `HIGH` finding. The same run remains the
   required merge check for PRs.
2. The repeated-failure issue is the on-call signal; a single failing PR does not open it.
3. A green `main` run comments on the issue and closes it. Do not close it manually while red.

**Triage.**
1. Open the failing run → job summary → `trivy-report` artifact. Identify the CVE, severity,
   package, installed/fixed version and target. A `Java` target comes from the SBOM, so the fix
   belongs in `backend/pom.xml` (`dependencyManagement` or a BOM override), not in a `.trivyignore`
   entry.
2. Reproduce locally with the same scan type and the `Trivy.Version` recorded in the artifact
   (`0.70.0` at the time of writing):
   ```sh
   cd backend && mvn -B org.cyclonedx:cyclonedx-maven-plugin:makeAggregateBom && cd ..
   docker run --rm -v "$PWD:/work" -w /work aquasec/trivy:0.70.0 \
     sbom --severity CRITICAL,HIGH --format table backend/target/bom.json
   docker run --rm -v "$PWD:/work" -w /work aquasec/trivy:0.70.0 \
     fs --severity CRITICAL,HIGH --skip-files '**/pom.xml' --format table .
   ```
3. Upgrade or pin the dependency to a fixed version. Keep the change in a dedicated PR and attach
   the Trivy result to the PR description.
4. If no fix exists, add a narrow `.trivyignore` entry **with** a justification, owner and removal
   condition, and get a security review. Never remove the gate, lower `--fail-on`, or ignore a
   whole package.
5. Re-run the report locally against the artifact:
   ```sh
   node scripts/trivy-regression-report.mjs --input trivy-results.json --summary false
   ```
6. Push the fix; the green `main` run closes the tracking issue automatically.

**Relation to the Jackson override floor.**
A gated Jackson finding (the summary calls this out explicitly) means one of two things:
- the resolved Jackson version fell below the floor (`2.21.7` for Jackson 2, `3.1.7` for Jackson 3)
  because a BOM/dependency change bypassed the override; or
- a new Jackson CVE exists above the current floor and the override must be raised.

Run:

```sh
backend/scripts/check-jackson-versions.sh
```

Confirm the output is at or above both floors. Do **not** delete `jackson-2-bom.version` /
`jackson-bom.version` or remove the floor check to make Trivy green. The removal condition is in
ADR-0005: only when Spring Boot's own BOM manages at least 2.21.7 and 3.1.7.

**Escalation.**
- Two consecutive failures: the tracking issue is open; assign the platform owner.
- Three or more failures, or a `CRITICAL` finding with no fix: open a security incident, record the
  compensating control and the decision to accept risk.
- If the GitHub API call in the notification step fails, the job summary/artifact still contain the
  full result; open the issue manually from the run and mention the failing step in the incident.

## O22 — Branch protection drift and break-glass (issue #178)

**Purpose.** `main` is protected by the live GitHub settings, not only by a document. The desired
policy is defined once in [`scripts/apply-branch-protection.sh`](../scripts/apply-branch-protection.sh)
(`REQUIRED_CHECKS` plus the rule values); `settings/branch-protection.json` is a generated snapshot.
[`branch-protection-drift.yml`](../.github/workflows/branch-protection-drift.yml) verifies the live
settings daily at 06:00 UTC, on demand, and whenever the workflow, script, tests or snapshot change.

**Token.** The drift job uses the `BRANCH_PROTECTION_TOKEN` repository secret. It needs repository
admin: read and write (classic token scope `repo`; fine-grained token permission
`Administration: read and write`). The script preflights the token scopes and the repository admin
permission before any mutation, so a weak token fails without partially applying the policy.

**Operator commands.**

```sh
scripts/apply-branch-protection.sh --dry-run --repo owner/repo   # plan, no API mutation
scripts/apply-branch-protection.sh --apply   --repo owner/repo   # idempotent create/update
scripts/apply-branch-protection.sh --verify  --repo owner/repo   # exit 1 on drift
```

**When the drift job fails.**

1. Read the `DRIFT <field>: expected ..., got ...` lines in the job log or the job summary. The field
   names map directly to the payload in the script (`required_status_checks.strict`,
   `required_status_checks.contexts`, `required_approving_review_count`, `allow_deletions`, ...).
2. Run `--dry-run` and attach its payload to the incident ticket or the change PR.
3. Run `--apply`, then `--verify`. Confirm the next scheduled drift run is green.
4. If the drift is a check-name change, update `REQUIRED_CHECKS` in the script and the workflow job
   name together. Never remove a check merely to unblock a red PR; fix or revert the failing job.
5. If protection was removed entirely, `--verify` reports `branch protection is not configured`.
   Restore it with `--apply` immediately.

**Single-maintainer merge policy.** The repository has one maintainer and GitHub never counts a
self-approval, so the reviewed policy keeps `required_approving_review_count` at 0 permanently. The
snapshot and the test suite encode that value, so the drift job stays green without a temporary
patch. Every other rule stays enforced: strict required checks, `enforce_admins`, conversation
resolution, the force-push block and the deletion block.

**Break-glass for the remaining rules.** Break-glass is still the path when a rule that is still
enforced has to change - a missing required check after a workflow rename, an unprotected branch, a
disabled rule:

1. Open an incident ticket with the reason, the PR that must merge, the owner who approved the
   exception and an expiry. No ticket, no exception.
2. Change only the rule the incident needs, through the policy source, so that `--apply` can
   reproduce the exact state instead of an ad-hoc API call.
3. Merge the urgent PR with all required checks green.
4. Immediately restore and prove the policy:

   ```sh
   scripts/apply-branch-protection.sh --apply --repo owner/repo
   scripts/apply-branch-protection.sh --verify --repo owner/repo
   ```

5. Append the merge to [`settings/break-glass-log.json`](../settings/break-glass-log.json) and
   [`docs/break-glass-log.md`](break-glass-log.md) in the same governance change: incident, PR,
   full merge SHA, merge time, green-check confirmation, `--apply` result and `--verify` result.
6. Attach the restore output, the green drift run and the green `main` CI run to the ticket, then
   close it. The incident cannot authorise any later merge; a new break-glass window needs a new
   incident. The committed log is validated by the branch-protection test suite.

The drift workflow must stay green outside an incident window. Do **not** disable `enforce_admins`,
required checks, force-push/deletion blocks, or delete the protection as a shortcut. Do not change
`REQUIRED_CHECKS` to bypass a failing check, and do not disable the drift workflow. When a second
maintainer is added, raise the approval count to 1 and enable `require_code_owner_reviews` in the
same reviewed policy change.

The historical windows (incidents #257 and #389) and their audit trail are in
[`docs/break-glass-log.md`](break-glass-log.md) and
[`settings/break-glass-log.json`](../settings/break-glass-log.json); they recorded the previous
policy, where the approval count was lowered only for the duration of a merge. The tests assert that
every covered merge has a full SHA, green checks, both restore results and a restored approval count.

## O23 — Release automation, emergency release and tag rollback (issue #179)

**Purpose.** Releases are produced by release-please from Conventional Commits. The version bump,
the manifest update and the `CHANGELOG.md` entry live in a release pull request that is reviewed
and tested before a tag exists. Full details are in the [release runbook](release-runbook.md).

**Flow.** Merge to `main` → green `CI` → `Release` workflow (`workflow_run`) opens or updates the
release PR → review and merge it → the next green `CI` run creates the tag and release exactly
once → the release job dispatches `CD` with the tag.

**Operator commands.**

```sh
pnpm release:dry-run                                   # next version + changelog entries
node scripts/release/lint-commits.mjs --from <sha> --to <sha>
node scripts/release/dry-run.mjs --dry-run --from v0.1.0 --to HEAD
```

`CHANGELOG.md` is bot-owned; a human edit fails the required `Release Checks` job. Never disable
that check or the changelog guard to unblock a pull request.

**Emergency release.** Never tag unverified code or bypass branch protection.

1. Open an incident ticket with the reason, owner and expiry.
2. Merge the fix through a normal pull request with all required checks green.
3. Let release-please update the release PR; if the bot is unavailable, run
   `npx release-please@17 release-pr` locally with `release-please-config.json` and
   `.release-please-manifest.json`.
4. Review and merge the release PR. The tag is still created only after the subsequent green CI
   run on `main`.
5. If the release workflow did not run, re-run the last `Release` workflow run for that green CI
   run (`gh run rerun <run-id>`); do not create the tag manually.

**Bad tag.** Never move a published tag and never force-push `main`.

1. Revert the offending commit with a Conventional Commit (`revert: ...`) so release-please
   produces the next patch release.
2. Roll the deployment back to the previous revision/image digest while the patch is prepared
   (`argocd app rollback awap-<env> <previous-revision>`).
3. If the tag points at the wrong commit, delete the GitHub release and tag
   (`gh release delete vX.Y.Z --yes --cleanup-tag`) and let release-please recreate it from the
   corrected history. Do not repair the changelog or manifest by hand.
4. Record the previous digest and the recovery tag in the incident ticket.

## O24 — Repository label and milestone drift (issue #180)

**Purpose.** The label taxonomy, milestone structure and merge policy are live GitHub state, not
only documentation. The desired state is defined once in
[`settings/repository-governance.json`](../settings/repository-governance.json); the label and
milestone tables in
[`repository-governance.md`](repository-governance.md#labels-and-milestones) are validated against
it by the test suite.
[`repository-governance-drift.yml`](../.github/workflows/repository-governance-drift.yml) verifies
the live labels and milestones weekly on Monday at 07:00 UTC, on demand, and when the desired state,
script, tests, workflow or governance document changes. The merge policy is applied by `--apply`;
the read-only drift job does not verify it because a `GITHUB_TOKEN` cannot read repository
administration settings.

**Token.** The drift job uses the built-in `GITHUB_TOKEN` with `contents: read` and `issues: read`.
Verification only needs read access and covers labels and milestones. Applying also changes the
merge policy and branch protection, so a manual `--apply` needs repository admin (fine-grained:
Administration: read/write; classic: `repo`). The script preflights the token scopes and the admin
permission before any mutation, so a weak token fails without partially applying the taxonomy.

**Operator commands.**

```sh
scripts/apply-repo-governance.sh --dry-run --repo owner/repo              # plan, no GitHub mutation
scripts/apply-repo-governance.sh --apply   --repo owner/repo              # idempotent create/update
scripts/apply-repo-governance.sh --verify  --repo owner/repo              # exit 1 on missing/drifted items
scripts/apply-repo-governance.sh --apply --prune --repo owner/repo        # delete retired labels explicitly
```

**When the drift job fails.**

1. Read the `DRIFT ...` lines in the job log or summary. A missing label is recreated by `--apply`; a
   label whose color or description drifted is updated in place. Duplicate milestone titles fail
   verification and must be reconciled manually.
2. Run `--dry-run` and attach its payload to the incident ticket or change PR.
3. Run `--apply`, then `--verify`. Confirm the next scheduled drift run is green.
4. If a desired milestone description or state changed, the same `--apply` updates the existing
   milestone instead of creating a duplicate.
5. `UNKNOWN` labels and milestones are informational. They are never deleted automatically. Do not
   delete an unknown label merely to make the report shorter; it may belong to Dependabot, a security
   scanner or an external integration.

**Retire a label without breaking existing issues.**

1. Add the replacement label to the desired state and run `--apply` first.
2. Update every automation rule, saved filter, dashboard query and external integration to the
   replacement label while the old label still exists.
3. Keep the old label during the migration window. `--verify` reports it as `UNKNOWN` but does not
   fail and does not delete it.
4. After the window, run `--apply --prune` explicitly. `--prune` deletes only labels absent from the
   desired state; it never deletes a desired label.
5. Record the old label, the replacement and the date in the change PR or incident ticket.

**Retire a milestone.** The script never deletes a milestone because deletion silently detaches every
issue that referenced it. Remove the milestone from the desired state, then close or delete it in
GitHub manually only after no open issue references it.

## O34 — AI latency and async jobs (issue #290)

**Symptoms.** `AwapAiLatencyHigh` (AI p95 > 5s), `AwapAiErrorRateHigh` (>10% `ERROR`/`TIMEOUT`) or
`AwapAiJobQueueWaitHigh` (queue wait p95 > 5s). Platform panels may be healthy: AI latency is a
separate SLO by design (see [`ai-latency-and-async-jobs.md`](ai-latency-and-async-jobs.md)).

1. Open the "AI request latency p50/p95/p99" panel. Break it down by `action` and `tier`: one tier
   regressing points at the routed model; every tier regressing points at the provider or network.
2. Compare `awap_ai_provider_duration_seconds` (tags `model`, `result`) with
   `awap_ai_request_duration_seconds`. Provider time close to request time means the provider is
   slow; a large gap means queueing or tool latency.
3. Read `outcome`: `TIMEOUT` means the provider exceeded its bounded timeout; `ERROR` means a non-2xx
   answer or a transport failure. `cache="hit"` series are expected to be fast.
4. For `AwapAiJobQueueWaitHigh`, inspect the async runner. The queue is bounded by
   `AI_JOB_MAX_JOBS` and a full queue returns `429`; look for orphaned long jobs before raising it.
5. A job result that looks stale: compare `prompt_version`/`prompt_hash` in the job response with
   `GET /api/v1/copilot/prompts`. A prompt change must create a new version file, never edit one.
6. If the provider is degraded, rely on the fallback path and move long work to the async endpoint.
   Do not raise the AI timeout without re-running the golden-set gate.
7. After changing any latency budget, re-run the isolation proof:
   `node --test "load-test/test/*.test.mjs"`.

## O35 — Release guard and rollback

The release-guard alerts implement the canary policy in
[`infra/release/canary-policy.json`](../infra/release/canary-policy.json). They
fire during the 5% → 25% → 100% rollout and mean "stop the rollout and roll
back", not "investigate later".

| Alert | Meaning | First action |
|---|---|---|
| `AwapReleaseCanaryFailureRate` | Workflow failure ratio above 5% during the window | Stop the rollout; check recent backend errors and dependencies. |
| `AwapReleaseCanaryLatencyP95` | p95 process duration above 1.5 s | Stop the rollout; check database, CDC and external providers. |
| `AwapReleaseCanaryDlqGrowth` | New dead letters during the window | Stop the rollout; inspect the DLQ topic and consumer lag. |

**Rollback (target < 30 minutes):**

1. Freeze the canary; do not advance the traffic percentage.
2. Roll the deployment back to the previous stable ReplicaSet/image digest
   (`argocd app rollback awap-<env> <previous-revision>` or the previous digest in the
   manifest). Kubernetes keeps the previous ReplicaSet, so the shift is a
   rollout undo, not a rebuild.
3. Verify health, error rate < 1%, p95 < 1.5 s, and that the release-guard
   alerts resolve. Check `rum-vital` log samples for error-shaped values.
4. Record the incident with the alert, the previous digest and the time of each
   step.
5. If the rollback fails, escalate to the database/CDC runbooks and deploy the
   previous release tag.

The canary itself is driven by the release workflow; this runbook is the
on-call contract. The full procedure, including the drill, lives in
[`release-runbook.md`](release-runbook.md#rollback-runbook-rto--30-minutes).

> Status: the local canary and rollback drill executed on 2026-11-24 in the controlled local HTTP harness (`local-http-canary-harness`, not production). Evidence: [`docs/release/evidence/canary-drill.json`](../docs/release/evidence/canary-drill.json) and [`2026-11-24-canary-drill.md`](../docs/release/evidence/2026-11-24-canary-drill.md). A live production canary remains deferred with the risk acceptance recorded in the evidence.

## O36 — JWT denials and revocation

Trigger: `AwapJwtDeniedSpike` (`reason="revoked"`) or `AwapJwtDenylistUnavailable` (issue #405).

The backend counts every rejected access token in `awap_jwt_denied_total{reason=...}`. The reason
label is low-cardinality and never contains token content:

| Reason | Meaning | First action |
|---|---|---|
| `revoked` | The token's `jti` is in the denylist (logout or admin revocation). | If the volume is unexpected, check who logged out and whether the token was replayed; a stolen token stops working here by design. |
| `denylist_unavailable` | Redis could not be read, so authentication failed closed. | Restore Redis; the backend rejects all tokens with a `jti` until it recovers. Check the backend↔Redis network policy and credentials. |
| `expired`, `not_yet_valid` | Clock or token lifetime problem. | Check NTP on the nodes; a 401 storm with `expired` means clock skew beyond the 30 s allowance. |
| `bad_issuer`, `bad_audience`, `unknown_kid` | Token from another issuer/audience or signed with a retired key. | Confirm `JWT_ISSUER`/`JWT_AUDIENCE` and that `JWT_ACTIVE_KID` is configured on every replica during rotation. |
| `malformed`, `bad_signature`, `invalid` | Corrupted or forged token, or missing `sub`/`tenantId`. | Treat a sustained rate as an attack signal and inspect the source IP with the WAF/rate-limit metrics. |

1. Confirm the scope: `sum by (reason) (increase(awap_jwt_denied_total[5m]))`.
2. For `revoked`, correlate with `auth/logout` logs and the `jwt:deny:*` key count in Redis; keys
   expire with the token, so growth should be bounded by active sessions.
3. For `denylist_unavailable`, check `redis_up` and the backend logs for "denylist lookup failed".
   Fail-closed means every affected request is a 401, not a security incident by itself.
4. For rotation problems, follow [JWT signing key rotation](secret-rotation.md#jwt-signing-key-rotation-kid).
   Never remove the only configured key to "fix" `unknown_kid`.
5. If a leaked signing key is suspected, remove it from `awap.security.jwt.keys` immediately (this
   invalidates its tokens) and revoke the refresh tokens; users log in again.

### Idempotent refresh inside the grace window (issue 532)

Two refresh calls with the same token inside `awap.auth.refresh-grace-seconds` (10 s) now receive the
**same** refresh token instead of two. A client that fans out (mobile SDK, retry loop) no longer has
to reconcile a second token, and a lost response can be replayed safely.

- `RefreshIdempotencyCache` keeps `familyId -> raw token` for the window (`SET NX` in Redis, an
  in-process Caffeine entry when Redis is disabled, plus an in-process copy as the outage fallback).
- The access token is still minted per call: two responses must not share a `jti`, or revoking one
  would revoke the other.
- `awap_auth_refresh_idempotent_hits_total{tenant}` counts the replayed answers; a spike is normal
  after a client-side retry storm, a sustained rate is a client bug worth reporting.
- Reuse **outside** the window is unchanged: the family is revoked and every token is denied. The
  cache never extends the window and never outlives it.

## O37 — Kubernetes probe semantics and readiness flaps

The Deployments separate liveness from readiness (issue #406):

- `startupProbe` → `/actuator/health/liveness` (backend), `/api/health/live` (frontend),
  `/api/v1/health/live` (AI layer). It allows 150 s (30 × 5 s) for Flyway migrations; a pod that
  exceeds it is restarted once.
- `livenessProbe` → the same process-only endpoint. **Liveness never checks a dependency.** A
  failing liveness probe means the process is wedged, not that Postgres is down.
- `readinessProbe` → `/actuator/health/readiness` (backend), `/api/health/ready` (frontend),
  `/api/v1/health/ready` (AI layer). The backend group includes `db`, `redis`, `kafka`,
  `outboxRelay` and `aiLayer`.

When readiness flaps:

1. `kubectl -n awap-prod describe pod <pod>` and check which probe failed.
2. `kubectl exec <pod> -- wget -qO- localhost:8080/actuator/health/readiness` (or port-forward)
   to see the failing component. Details are hidden in prod (`show-details: never`); use the
   component-specific metrics or the backend logs instead.
3. A readiness failure removes the pod from the Service but must **not** restart it. If
   `kubectl get pods -w` shows restarts, the liveness probe is failing for a dependency reason —
   treat that as a regression of this ADR, not as normal behaviour.
4. `outboxRelay` reports `UNKNOWN` until the first relay run; that is not a failure. If it stays
   `DOWN`, follow O31 (node timeouts) / the outbox runbook.
5. `aiLayer` is only in the readiness group when `awap.ai.layer.enabled=true`. A minimal
   deployment without the AI layer stays Ready.
6. The startup log prints `Readiness health group resolved N of M contributor(s): [...]; unresolved
   (optional integration disabled or misspelled): [...]`. An unresolved name that is **not** one of
   the documented optional integrations (`aiLayer`, or `kafka`/`redis` when health is deliberately
   disabled) is a typo or a rename in `application.yml`; fix the group list instead of ignoring it,
   and `ReadinessGroupITest` fails the build for the same reason (issue 527).

Do not "fix" a readiness flap by pointing liveness at the aggregate health endpoint or by removing
the dependency from the group; scale/repair the dependency instead.

## O39 — Nightly mutation-suite alert (issue #531)

**Purpose.** The full PIT suite runs only in `nightly.yml`; the PR jobs run the scoped profile. A
nightly suite that has been red for weeks is a safety net that no longer exists, and the run page is
a tab nobody opens. `scripts/ci/nightly-health.mjs` turns two consecutive bad nights into one owned
issue.

**Signal.**

| Surface | Contents |
|---|---|
| Tracking issue | `ci: the nightly mutation suite is failing repeatedly`, labels `kind/reliability` and `ci-alert`, body lists the streak, every failed run and the failed step names |
| Job | `Nightly health` in `nightly.yml` runs with `if: always()`, so a failed mutation job still triggers the check |
| Recovery | The first green nightly run comments and closes the issue automatically |

The job itself is red when the alert condition is met (`nightly-health.mjs` exits `1`), so the nightly
run cannot look green while the safety net is down.

**When it fires.**
1. Open the newest failed run linked from the issue. The step name says which profile
   (`Mutation testing (PIT >= 80%)`, `Notification read mutation testing (PIT >= 85%)`, …).
2. Reproduce locally: `cd backend && ./mvnw -B -Ppit test-compile
   org.pitest:pitest-maven:mutationCoverage` (or the profile from
   `scripts/ci/select-pit-profile.mjs`). PIT writes its report to `target/pit-reports`.
3. A surviving mutant that a test used to kill is a real regression: fix the test or the production
   branch, never lower the threshold in `backend/pom.xml`.
4. A `429` from Maven Central is infrastructure, not a mutation regression: rerun the failed job once;
   every Maven call in the workflow goes through `scripts/maven-retry.sh`.
5. Do not close the tracking issue by hand while the suite is red — the next green run closes it and
   records the evidence.

## O38 — Idempotent workflow-start race (issue #411)

Trigger: `AwapIdempotencyRaceErrors`.

`awap_idempotency_races_total` counts workflow starts that collided on the `(tenant_id,
idempotency_key)` unique constraint, tagged by `outcome`:

- `replayed` — the losing start replayed the committed winner because the payload matched.
- `conflict` — the losing start reused the key with a different workflow or context and was
  rejected with a 409.
- `error` — the collision was not an idempotency reuse (blank key or a different unique index), so
  the request was rejected. A non-zero count is unexpected.

When `AwapIdempotencyRaceErrors` fires:

1. Confirm the unexpected outcome with `sum(awap_idempotency_races_total{outcome="error"})`.
2. Search the backend logs for "A workflow start collided on a non-idempotency constraint."
3. Check the `workflow_instances` unique constraints for a new index the idempotency resolver does
   not account for, and confirm clients are not sending blank `Idempotency-Key`s on starts that
   collide on another index.

## RUM vitals alerts

Trigger: `AwapRumLcpP75Slow`, `AwapRumLcpP75Critical`, `AwapRumInpP75Slow`, `AwapRumClsP75High`,
`AwapRumSamplesMissing` or `AwapRumIngestDropping` (issue #375).

1. Open the "Real-user LCP p75 by route and release" and "Real-user INP and CLS p75 by route" panels
   and note the `release` label of the offending series. Compare it with the previous release over the
   same window; a step change at a release boundary is a release regression, not organic drift.
2. Confirm the sample count. Every threshold rule already requires more than 50 samples, so a firing
   alert has a usable population, but a sharp drop in `awap_rum_vital_samples_total` means the
   population changed rather than the performance.
3. Run the release gate locally against the two cohort snapshots:
   `node scripts/release/rum-gate.mjs --stable docs/release/evidence/rum-stable.json --canary <snapshot> --report /tmp/rum-gate.md`.
4. For an LCP regression check the usual suspects first: an unoptimised hero image, a new
   render-blocking script, a font swap, or a route that stopped being statically rendered.
5. For INP, look at long tasks added to the interaction path (a large synchronous filter or a chart
   re-render) and confirm the route still uses the shared virtualised list.
6. For CLS, look for late banners, images without dimensions and cookie/consent overlays that mount
   after the first paint.
7. `AwapRumSamplesMissing` means the pipeline, not the browser: check the `rum_vitals` flag, the
   `/api/rum/metrics` scrape target and whether a proxy started stripping `text/plain` responses.
8. `AwapRumIngestDropping` names the reason in the label: `unknown_metric` means a new vital name
   needs an allowlist entry, `invalid_value` a client bug, `cardinality` a route that needs adding to
   the allowlist (or a real cardinality leak worth a postmortem).
9. Roll back with the normal release procedure when the flag persists for two windows; record the
   canary-versus-stable numbers in the incident.

## O16 — Dependency layer outages (issue #420)

The application owns three Deployments; every dependency is a Service in the same namespace
(real in dev/kind, `ExternalName` to a managed endpoint in staging/prod). Readiness includes
`db`, `redis`, `kafka`, `outboxRelay` and `aiLayer`, so a dependency outage removes replicas from
the Service without restarting them (liveness is process-only).

1. Identify the failing dependency:
   `kubectl -n <ns> get endpoints postgres redis kafka opensearch otel-collector` and
   `kubectl -n <ns> describe pod -l app=awap-backend`.
2. PostgreSQL: in dev check `kubectl -n awap-dev get statefulset,pvc`; in staging/prod open the
   managed-instance incident. The backend cannot serve writes until the database recovers.
3. Redis: the JWT denylist and rate-limit budgets fail closed. Expect 503/429 while Redis is down;
   restore Redis before rolling the backend.
4. Kafka/OpenSearch: managed SLO-owned. In dev they are disabled by the overlay flags
   (`FEATURE_CDC=false`, `KAFKA_ENABLED=false`, `OPENSEARCH_ENABLED=false`); an outage degrades
   CDC/analytics, not request serving.
5. MinIO/object storage: uploads fail with `FILE_*` errors; readiness stays UP because file storage
   is not in the readiness group. Verify `awap-backend-secrets` and `awap-infra-secrets` are
   `SecretSynced`.
6. Prometheus/Grafana/OTel: request serving continues. If metrics are missing, check the
   `awap-prometheus-config` target and the OTel collector Service endpoint.
7. Vault/ESO: a pod keeps the last mounted Secret until it restarts when an ExternalSecret is not
   synced. Rotate per [`secret-rotation.md`](secret-rotation.md); never create a plaintext Secret
   to "fix" it.
8. A PVC above 80% fires the capacity alert; expand or move the data before 90%.
9. After recovery run `make k8s-smoke` and
   `node infra/k8s/scripts/validate-overlays.mjs` to prove the dependency contract still resolves.

## Session compromise handling

Refresh tokens are grouped into **families**, one family per login (issue #423). Every rotation
keeps the family, and presenting a token that was already rotated is a replay: the whole family is
revoked, the user must log in again, and the event is counted.

1. **Symptom.** `AwapRefreshTokenReuseDetected` fires (`increase(awap_auth_refresh_reuse_total[5m]) > 0`).
   The response to the caller is a plain `401` with the same body as an invalid token — by design,
   so an attacker learns nothing.
2. **What already happened.** `awap_revoke_refresh_family(family, true)` revoked every active token
   of that login session and set `reuse_detected` on the family rows. The access tokens issued by
   that family are denylisted in the same step (issue 523): each refresh-token row carries the
   `access_jti` of the access token issued with it, so the revocation writes every still-valid
   `jti` to the denylist with its remaining lifetime as the TTL. The attacker's bearer token is
   refused on the **next request** with the same `401` body as any other invalid token; there is no
   fifteen-minute window left to accept. `awap_auth_denylisted_requests_total{outcome="denied"}`
   counts those refusals. If the denylist store is unreachable the lookup fails closed
   (`outcome="unavailable"`, `503` to the caller) and `AwapAccessTokenDenylistUnavailable` pages.
3. **Evidence.** Search the logs for `Refresh token reuse detected`; the line carries `tenantId`,
   `userId`, `familyId`, the number of revoked tokens and the number of denylisted access tokens,
   never token material. Correlate with `awap_auth_refresh_grace_reissue_total` to separate a real
   replay from a two-tab race.
4. **Contact the tenant.** Use the tenant id from the log line and the break-glass procedure only
   if the tenant owner cannot be reached.
5. **Legitimate concurrent refreshes** (two tabs, a retry loop) land inside
   `awap.auth.refresh-grace-seconds` (default 10 s). They get a fresh token in the same family and
   are counted in `awap_auth_refresh_grace_reissue_total`; `AwapRefreshGraceReissueSpike` warns when
   that becomes abnormal.
6. **Logout** revokes the whole family of the presented token and denylists the family's
   still-valid access tokens, so a logged-out session cannot be replayed from another device with
   either token.

## O40 — Task SLA reminders (issue 626)

`TaskReminderScheduler` publishes a `TASK_REMINDER` notification request for every configured
reminder offset before a task SLA deadline. Each tick claims due rows with `FOR UPDATE SKIP LOCKED`,
increments the next tick interval from `awap.task.reminder-interval-ms` (default 30000 ms), and
writes the durable `task_reminder_sends` marker and the outbox row in one transaction. The
notification request then takes the standard outbox, dedupe, retry and DLQ pipeline.

- **Metrics**: `awap.task.reminder.sent` (`source` = APPROVAL, TASK, MANUAL, UNKNOWN),
  `awap.task.reminder.skipped` (`reason` = terminal, paused, not_due, duplicate) and
  `awap.task.reminder.failed` (`source`). Template fallbacks surface on
  `awap.notification.producer.template-fallback` with `eventType=TASK_REMINDER`.
- **Nothing sent for an open task**: confirm the task still has `sla_reminder_due_at` due, its
  status is OPEN, ASSIGNED or IN_PROGRESS, and its workflow instance is not PAUSED. A paused
  workflow resumes on the next tick once resumed; a terminal task never sends again.
- **Duplicate or missing reminder**: inspect `task_reminder_sends` for `(task_id, offset_minutes)`.
  One row per sent offset is expected; a replay attempt hits the unique constraint and adds no
  second outbox row. A failed tick rolls back both the marker and the outbox row, so the next tick
  retries cleanly.
- **Delivery failures**: the reminder is a normal notification request; follow
  `docs/notification-providers.md` for provider errors. Retryable failures are retried by
  `NotificationRetryScheduler`; permanent failures land in the notification DLQ and can be replayed
  from the admin DLQ view once the provider is fixed.
- **Replay steps**: to re-send a specific offset after a provider outage, resolve the notification
  request through the DLQ replay path rather than deleting the `task_reminder_sends` row; deleting
  the marker only makes sense when the task is still open and the reminder was never accepted by
  the outbox (verify the outbox row is absent first).
- **Customer SLA notifications (issue 628)**: `SLA_WARNING` and `SLA_BREACH` requests are emitted
  by `SlaNotificationProducer` for the contacts in `sla_contact_policies` (tenant admins by
  default, then the tenant owner). Metrics: `awap.sla.notifications{eventType,result}` for scheduled
  requests, `awap.sla.notification.skipped{eventType,reason}` for `suppressed` or `no_recipient`,
  and `awap.sla.notifications.fallback{reason=owner}` when the admin list is empty. Dedupe markers
  live in `sla_notification_dedupes` (`SLA_WARNING:<deadlineId>` / `SLA_BREACH:<deadlineId>`);
  audit rows use entity type `SLA_NOTIFICATION` with actions `SLA_NOTIFICATION_SCHEDULED` and
  `SLA_NOTIFICATION_SKIPPED` (the skip reason is in the new value). Delivery failures follow the
  standard notification retry and DLQ replay path, and a suppressed recipient stays skipped until
  removed from `notification_suppressions`.

## O15 — On-call, incident response and DR

- Severity tiers (Sev1/Sev2/Sev3), paging and escalation are defined in
  [`incident-response-runbook.md`](incident-response-runbook.md). The on-call rotation,
  escalation path, handover notes and alert routes are versioned in
  [`infra/oncall/rotation.json`](../infra/oncall/rotation.json) (schema
  [`rotation.schema.json`](../infra/oncall/rotation.schema.json)) and validated by
  `scripts/validate-oncall-rotation.mjs`; the weekly handover reminder runs from
  `.github/workflows/oncall-handover.yml`.
- Operational incident records (opening from critical alerts, timeline capture, postmortem
  generation, closure and CI overdue checks) are documented in
  [`docs/incidents/README.md`](incidents/README.md); `scripts/check-incidents.mjs` validates them
  against the same `SEV1`/`SEV2`/`SEV3` vocabulary as the product incident model (issue #630).
- Backup/PITR, cross-region replication and failover are defined in
  [`dr-runbook.md`](dr-runbook.md).
- Capacity planning and autoscaling policies are in [`capacity-planning.md`](capacity-planning.md);
  release/rollback procedures are in [`release-runbook.md`](release-runbook.md).
- SLOs and alert rules are in [`infra/prometheus/alert-rules.yml`](../infra/prometheus/alert-rules.yml).

## O42 — SLO catalogue and error-budget policy

The per-service SLO catalogue lives in [`infra/observability/slo.json`](../infra/observability/slo.json)
with the rendered table in [`docs/slo-catalogue.md`](slo-catalogue.md). It covers backend HTTP
availability and latency, frontend Core Web Vitals, AI layer latency and error ratio, notification
delivery, outbox freshness, backup/DR freshness and workflow/data integrity. Each entry carries an
SLI metric from [`infra/grafana/metric-catalog.json`](../infra/grafana/metric-catalog.json), an
objective, a window, an owner and a runbook link. Every alert in
[`infra/prometheus/alert-rules.yml`](../infra/prometheus/alert-rules.yml) maps to one SLO in the
`alert_map`; `node infra/observability/validate-slo-catalogue.mjs` fails on an uncatalogued metric,
an invalid objective or window, a dead runbook anchor, a missing recording rule or an orphan alert.

Multi-window error-budget burn rules (`awap:slo:backend_http_burn_rate:*`) page critical at
`AwapSloAvailabilityBurnRateFast` (5m and 1h burn above 14.4x the 99.9% budget) and warn at
`AwapSloAvailabilityBurnRateSlow` (30m and 6h burn above 6x). The availability ratio, remaining
error budget and latency p95 recording rules feed the SLO panels.

**Review cadence:** the SLO targets, windows, owners and thresholds are reviewed monthly by
Platform SRE against the measured baseline, and on every material architecture change. A target
is raised only when the measured four-week baseline supports it; rationale is mandatory in the
catalogue.

**Error-budget policy:** when the remaining error budget reaches zero, or a fast burn-rate alert
fires, freeze non-emergency feature releases and roll back the canary (see
[O35](#o35--release-guard-and-rollback)). Resume releases only after the burn rate is below the
slow threshold and the root cause has a tracked fix. Slow burn opens an incident-review item and
allows critical fixes only.

## O41 Backup and replication alerts

The backup and replication CronJobs push gauges to the `prometheus-pushgateway` service and the
`awap-pushgateway` scrape job in `infra/prometheus/prometheus.yml`. The `awap-backup-replication`
rule group defines these alerts:

| Alert | Meaning | First response |
|---|---|---|
| `AwapBackupJobFailed` | `awap_backup_last_run_failed == 1` for 5 minutes | Inspect `kubectl -n awap get jobs,pods -l app=awap-pg-backup` and the pod logs for the encryption, bucket provisioning or upload failure. |
| `AwapBackupMissing` | No successful backup for more than 26 hours | Confirm the CronJob schedule and `awap-postgres-backups` lock/versioning, then replay with `kubectl -n awap create job --from=cronjob/awap-pg-backup awap-pg-backup-replay-$(date +%s)`. |
| `AwapBackupMetricsMissing` | `absent_over_time(awap_backup_last_success_timestamp_seconds[26h])` for 10 minutes | Dead-man rule: the backup success series vanished. Check the Pushgateway target, the `metrics-reporter` sidecar and the reporter ConfigMap, then replay the backup job. |
| `AwapRestoreDrillFailed` | `awap_restore_drill_last_run_failed == 1` for 5 minutes | Open the latest restore drill evidence, inspect the failed stage (credential preflight, backup fetch, restore, readiness or Flyway validation), fix it and rerun the Restore Drill workflow. |
| `AwapRestoreRpoBreach` | `awap_restore_drill_measured_rpo_seconds > 900` for 5 minutes | Compare the measured RPO with the 900 second target, inspect the PITR drill evidence and WAL archive lag, replay WAL or trigger a fresh PITR drill before closing the incident. |
| `AwapReplicationJobFailed` | Replication run failed | Inspect `kubectl -n awap get jobs,pods -l app=awap-minio-replication` and confirm the DR MinIO endpoint and credentials. |
| `AwapReplicationLagHigh` | Replication lag above 900 seconds (RPO breach) | Replay the mirror with `kubectl -n awap create job --from=cronjob/awap-minio-replication awap-minio-replication-replay-$(date +%s)` and record the breach window in the incident note. |
| `AwapReplicationSuccessMissing` | Replication success metric absent for 10 minutes | Confirm the mirror job is scheduling (`*/5 * * * *`), not skipped by Forbid overlap, and the reporter sidecar can reach the Pushgateway. |
| `AwapReplicationRunSlow` | Last mirror run exceeded the 300 second interval | Compare `awap_replication_last_run_duration_seconds` with the 300 second interval, inspect the mirror pod deadline (`activeDeadlineSeconds: 240`) and confirm the next scheduled run is not skipped. |

Backup and restore alerts carry `service: backup` and replication alerts carry
`service: replication`; Alertmanager groups and deduplicates by `service` and `alertname`
([`infra/prometheus/alertmanager.yml`](../infra/prometheus/alertmanager.yml)). Alert annotations
carry counts and timestamps only, never paths, credentials or tokens.

Full DR procedure, RPO/RTO targets and replay instructions are in
[`dr-runbook.md`](dr-runbook.md).
