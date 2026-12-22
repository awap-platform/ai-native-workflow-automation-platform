# Advanced analytics aggregations (issue #285)

The dashboard is served by `GET /api/v1/analytics/dashboard`. Every request is tenant-scoped by
the authenticated session (`INSTANCE_READ`), interpreted in UTC, and bounded to 366 days.

## Sources of truth

| Data | Source | Why |
|---|---|---|
| Daily totals, event counts and average durations | PostgreSQL `analytics_aggregates` | Authoritative, transactional and cheap to read. |
| Duration percentiles, task cycle time, approval latency, node bottlenecks, trend windows | PostgreSQL `analytics_event_samples` (bounded raw-event samples) | Exact percentiles cannot be reconstructed from daily sums. |
| High-volume raw-event exploration | OpenSearch analytics index | Optional best-effort mirror; the dashboard never invents values when it is unavailable. |

`dataCompleteness` reports which sources answered. When `rawEventsAvailable` is `false`, the API and
the dashboard render an explicit partial state; daily totals remain authoritative.

## Query contract

| Parameter | Values | Default | Bound |
|---|---|---|---|
| `from` | ISO date (UTC) | `to - 6 days` | inclusive |
| `to` | ISO date (UTC) | today | inclusive |
| `granularity` | `DAY`, `WEEK`, `MONTH` | `DAY` | WEEK starts on ISO Monday, MONTH on day 1 |
| `groupBy` | `EVENT_TYPE`, `NODE`, `WORKFLOW` | `EVENT_TYPE` | `WORKFLOW` groups by instance ID |
| `limit` | integer | `10` | 1–50 |

Invalid dates, an inverted range, a range over 366 days, an unknown granularity/group-by or an
out-of-range limit return `400`. A missing authentication context returns `401`; a caller without
`INSTANCE_READ` returns `403`.

## Metrics and dimensions

| Metric | Definition | Dimensions |
|---|---|---|
| `dailyTotals` | Tenant/day/event-type count, total duration and average duration | day, event type |
| `timeBuckets` | Daily totals rolled up to DAY/WEEK/MONTH | bucket, event type |
| `workflowDuration` | Nearest-rank p50/p90/p95/p99 of `WORKFLOW_COMPLETED` durations | tenant, window |
| `taskCycleTime` | Nearest-rank percentiles of `TASK_COMPLETED` durations | tenant, window |
| `approvalLatency` | Nearest-rank percentiles of `APPROVAL_COMPLETED` durations | tenant, window |
| `failureRate` | `WORKFLOW_FAILED / (WORKFLOW_COMPLETED + WORKFLOW_FAILED)` | tenant, window |
| `slaBreachRate` | `SLA_BREACHED / all events` | tenant, window |
| `bottlenecks` | Nodes ranked by average duration, then node ID | node |
| `groups` | Count, average and p95 for the selected `groupBy` | event type, node or workflow instance |
| `trend` | Current-window sample count vs the equally sized preceding window | tenant |

Percentiles use nearest rank: `index = ceil(p / 100 * n) - 1`, clamped to the sorted sample list.
An empty sample set returns `null` percentiles and `sampleCount = 0`, never a fabricated zero.

## Performance and isolation

- The query is read-only with a five-second transaction timeout.
- The date range is capped at 366 days and every ranking is capped by `limit`.
- Repository queries always include `tenant_id`; PostgreSQL row-level security enforces the same
  boundary with `FORCE ROW LEVEL SECURITY`.
- Raw-event samples contain identifiers and durations only, never free-form payloads or PII.

## Phase 8 console projection

`GET /api/v1/analytics/overview` is the single metric source used by the Phase 8 screen. It
returns the advanced dashboard plus `eventTotals`, folded per event type by the server, and
`totalEvents`. Cards, chart labels, totals tables and drill-down all read this projection, so a
client-side sum can never disagree with the API.

`GET /api/v1/analytics/drilldown` pages the bounded raw samples for one event type
(`page`/`size`, maximum 50). A failure from the raw-event store returns `partial=true` with an
explanatory `detail` and no rows; it never returns an empty page as if the window were genuinely
empty.

`GET /api/v1/analytics/export` returns the authoritative daily rows as CSV. The query uses the same
366-day bound and the same `AnalyticsDashboardQuery` validation as the dashboard, so a reversed or
oversized range is a `400`.

The Phase 8 behaviour, test map and honest limitations are documented in
[`ui-ux/phase-8-analytics-admin.md`](ui-ux/phase-8-analytics-admin.md).

## SLA breach detection and report (issue 627)

`SlaBreachDetector` ticks every `awap.sla.breach-interval-ms` (default 30000 ms) and detects
missed task SLAs (`tasks.escalate_at` on tasks that are still OPEN, ASSIGNED or IN_PROGRESS) and
missed process SLAs (`workflow_instances.sla_deadline_at` on non-terminal, non-paused instances).
Rows are claimed with `FOR UPDATE SKIP LOCKED`; paused workflows and terminal tasks are skipped.

- **One row per missed deadline**: each breach inserts a row into `sla_breaches` (migration V75)
  with the unique `(tenant_id, breach_key)` constraint, where `breach_key` is
  `<TASK|PROCESS>:<subjectId>:<deadlineEpochMillis>`. A replayed tick, a re-detected deadline or a
  second detector instance hits the unique key and records nothing further.
- **Event and metric**: the same transaction writes the `ANALYTICS_EVENT` outbox row (routed to
  the `analytics.events` topic with the existing analytics DLQ) whose payload is an `SLA_BREACHED`
  analytics event with tenant, task or workflow instance id, source, severity and overdue
  duration, and increments `awap.sla.breaches` with tags `tenant`, `source` (TASK, APPROVAL,
  MANUAL, PROCESS or UNKNOWN) and `severity` (LOW, MEDIUM, HIGH, CRITICAL or UNKNOWN). Severity is
  derived from how late the breach was detected: up to 1 minute LOW, up to 15 minutes MEDIUM, up
  to 60 minutes HIGH, later CRITICAL. Unknown tag values normalize to the single `UNKNOWN` bucket
  so metric cardinality stays bounded.
- **Report endpoint**: `GET /api/v1/analytics/sla-breaches?from=<instant>&to=<instant>` returns the
  JSON report (`from`, `to`, `total`, `rows`) and the same path with `Accept: text/csv` streams a
  CSV export with a header row and one line per breach (`Content-Disposition:
  attachment; filename="awap-sla-breaches.csv"`). The range is the UTC half-open interval
  `[from, to)`: a breach detected exactly at `from` is included, one detected exactly at `to` is
  excluded. An inverted range, a missing bound or a range longer than 366 days returns `400`
  Problem Detail. Rows are capped at 10000 per request (total still reports the full count) and
  the CSV export streams rows instead of buffering the whole table. The endpoint is tenant-scoped
  by the session and RLS and requires `INSTANCE_READ`.
- **Failures**: the breach row and the outbox event commit or roll back together. If the
  analytics sink or the relay fails after commit the breach row stays recorded and the outbox row
  is retried by the relay, so a sink outage never loses a breach.

## Monthly SLA reports (issue 629)

`SlaMonthlyReportScheduler` runs on `awap.sla.monthly-report-cron` (default `0 15 1 1 * *`, the
first day of every UTC month at 01:15) and generates one immutable report per active tenant for the
previous UTC calendar month.

- **Sources**: task deadlines (`tasks.escalate_at` grouped by `sla_source`), process deadlines
  (`workflow_instances.sla_deadline_at` as `PROCESS`), warnings (durable `sla_notification_dedupes`
  rows with `event_type = 'WARNING'`) and breaches (`sla_breaches`). Every range is the UTC
  half-open month `[monthStart, nextMonthStart)`: an event at the first instant of the month is
  included and an event at the next month start is excluded.
- **Idempotent storage**: one row per `(tenant_id, report_month)` in `sla_monthly_reports`
  (migration V77) with forced row-level security. A rerun hits the unique key, ignores the insert
  and returns the stored payload unchanged, so historical report content never changes.
- **Content**: totals for deadlines, warnings and breaches, the breach rate (breaches divided by
  deadlines, 0 when there are no deadlines), a per-source breakdown and the top five breaching
  workflow processes by workflow definition id. An empty month produces a valid zero report.
- **Download**: `GET /api/v1/analytics/sla-monthly-reports/{month}` with a `YYYY-MM` month returns
  the stored report as JSON, or as CSV (`Accept: text/csv`, header
  `month,row_type,key,deadlines,warnings,breaches,breach_rate,breach_count` with `TOTAL`, `SOURCE`
  and `PROCESS` rows) with `Content-Disposition: attachment; filename="awap-sla-monthly-report-<month>.csv"`.
  A malformed month is a `400` Problem Detail, a month without a stored report for the caller's
  tenant is a `404`, and the endpoint requires `INSTANCE_READ`.
- **Optional notification**: when `awap.sla.monthly-report-notify=true`, tenant admins receive one
  `NOTIFICATION_REQUESTED` record through the existing notification pipeline (template
  `sla-monthly-report`, business key `sla-monthly-report:<tenantId>:<month>`) with the report id,
  totals and a link. A notification failure is counted and logged; the stored report is kept.
- **Metrics**: `awap.sla.monthly.reports` (counter, tag `result` = `success`, `failure` or
  `notification_failed`) and `awap.sla.monthly.report.duration` (timer).
- **Retention**: report artifacts are retained for `awap.sla.monthly-report-retention-months`
  (default 24) and rows generated before the retention cutoff are deleted by the monthly run.
  The stored payload is immutable for the retention window; the table is bounded by the number of
  active tenants times the retained months.
