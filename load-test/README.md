# Load Test

Repeatable multi-tenant load coverage for the AWAP platform, driven by k6 against the Docker
Compose stack. The suite covers workflow starts, analytics queries, document upload/list,
notification fan-out and webhook retry pressure.

## Scenarios

| k6 scenario | Flow | Threshold |
|---|---|---|
| `multi_tenant_ramp` | `/actuator/health` + `/api/v1/workflow-instances` ramp 1 → 200 VUs | `http_req_failed < 5%`, p95 < 2s |
| `outbox_relay_burst` | concurrent workflow starts through the outbox relay | p95 < 2s |
| `analytics_ingestion` | `/api/v1/analytics/summary` at 50 rps | p95 < 2s |
| `document_upload_download` | document presign + listing | presign p95 < 500ms |
| `notification_fanout` | inbox + unread count at 25 rps | p95 < 2s |
| `webhook_retry_pressure` | retries against the fake webhook target | `webhook_retry_lag` p95 < 10s |

Custom trends: `analytics_query_latency`, `document_presign_duration`, `document_scan_duration`,
`notification_fanout_latency`, `webhook_retry_lag`, plus the `webhook_retries` counter.

## Run locally

```bash
# 1. Stack
cd infra && docker compose up -d --build && cd ..

# 2. Fake webhook target (local-only; never point the test at a real host)
FAILURE_RATE=0.3 FAILURE_STATUS=500 LATENCY_MS=25 node load-test/fake-webhook.mjs &

# 3. Seed a tenant and export the ids/token/CSRF token (also written to load-test/seed.json)
node load-test/seed.mjs
set -a; . <(node -e 'const s=require("./load-test/seed.json").tenants[0];
console.log(`TENANT_ID=${s.tenantId}\nACCESS_TOKEN=${s.token}\nCSRF_TOKEN=${s.csrfToken}\nTENANT_SLUG=${s.slug}`)'); set +a

# 4. Full nightly profile
k6 run load-test/k6/awap-load-test.js \
  -e API_BASE=http://localhost:8080 -e WEBHOOK_TARGET=http://localhost:9099/webhook

# 5. PR smoke profile (low VUs, under five minutes)
K6_SMOKE=1 k6 run load-test/k6/awap-load-test.js -e API_BASE=http://localhost:8080
```

`GOFLAGS`/`k6` are not required for the static checks:

```bash
node --test "load-test/test/*.test.mjs"   # scenario, tenancy, SLO, retry-model and CDC unit tests
```

## 1000+ tenant suite (issue #201)

A second k6 script proves tenant isolation, serialized approvals and idempotent starts under
1000+ concurrent tenants. The methodology, SLO table and nightly publication are documented in
[`docs/benchmarks/tenant-load-methodology.md`](../docs/benchmarks/tenant-load-methodology.md).

| Scenario | Flow | SLO |
|---|---|---|
| `tenant_isolation` | own instance list + a neighbour's instance probe at 50 iterations/s | p95 < 2s, p99 < 4s, error rate < 1%, zero leaked rows |
| `approval_race` | task create + five parallel approvals at 10 iterations/s | p95 < 1.5s, p99 < 3s, exactly one winner |
| `idempotent_start` | the same `Idempotency-Key` twice at 10 iterations/s | p95 < 2s, p99 < 4s, never a second instance |
| `tenant_isolation_ramp` | one VU per seeded tenant, ramping to 1000 | no latency budget at saturation; zero leaked rows, cross-tenant denials, overall error rate < 1% |

```bash
# Plan validation only (what CI's static job runs)
node load-test/seed-tenants.mjs --tenants 1000 --dry-run

# Seed 1000 tenants (concurrent, retried, resumable with --start-index)
API_BASE=http://localhost:8080 node load-test/seed-tenants.mjs --tenants 1000 --concurrency 16

# Run and evaluate (k6 exits 99 on a threshold breach; report-slo.mjs exits 1 on a regression)
k6 run load-test/k6/awap-tenancy-load-test.js \
  --summary-export=load-test/results/tenancy-summary.json \
  -e API_BASE=http://localhost:8080 -e TENANTS_FILE="$PWD/load-test/tenants.json"
node load-test/report-slo.mjs --summary load-test/results/tenancy-summary.json --tenants 1000 \
  --output load-test/results/tenancy-slo-report.json

# Database-level RLS assertion as the non-superuser runtime role
docker compose -f infra/docker-compose.yml exec -T postgres \
  psql -v ON_ERROR_STOP=1 -U awap_app -d awap \
    -v tenant_id=<tenant-a> -v foreign_id=<tenant-b> -f /dev/stdin \
  < load-test/verify-isolation.sql
```

`load-test/tenants.json` holds 1000 bearer/CSRF credentials and is gitignored. The nightly workflow
never uploads it. A double approval answers one 200 and four 409s: the backend maps a lost
optimistic-lock race to `409 RESOURCE_CONFLICT` (see `GlobalExceptionHandler`) instead of a 500.

## Polling vs CDC benchmark (issue #159)

The benchmark measures the real outbox publication path in the Compose stack. Polling lag is
`published_at - created_at` from Postgres; CDC lag joins Debezium's Kafka record timestamp to the
same outbox row through the EventRouter `id` header.

```bash
# 1. Main stack (Postgres defaults to wal_level=logical) and the CDC worker
cd infra && docker compose up -d --build && cd ..
docker compose -f infra/docker-compose.cdc.yml up -d
DB_HOST=postgres DB_PORT=5432 DB_USER=awap DB_PASSWORD=awap DB_NAME=awap \
  ./infra/debezium/register-connector.sh

# 2. Seed one tenant and generate deterministic outbox events
node load-test/seed.mjs
set -a; . <(node -e 'const s=require("./load-test/seed.json").tenants[0];
console.log(`TENANT_ID=${s.tenantId}\nACCESS_TOKEN=${s.token}\nCSRF_TOKEN=${s.csrfToken}`)'); set +a
node load-test/generate-outbox-events.mjs --count 200 --concurrency 10

# 3. Collect both modes (TENANT_ID limits the sample to this run's tenant)
node load-test/collect-outbox-lag.mjs both --output-dir load-test/results --wait-drain

# 4. Print p50/p95/max for polling and CDC plus the evaluateCutover() verdict
node load-test/cdc-benchmark.mjs load-test/results/polling.json load-test/results/cdc.json \
  --output load-test/results/cdc-benchmark.json --require-cdc
```

The latest measured baseline is
[`docs/benchmarks/cdc-benchmark-2026-11-02.json`](../docs/benchmarks/cdc-benchmark-2026-11-02.json).
CDC is optional during collection (a missing connector is recorded, not treated as an error);
`--require-cdc` makes an absent connector or an empty sample set fail the benchmark.

## Debezium outbox end-to-end (issue #161)

[`cdc-e2e.mjs`](cdc-e2e.mjs) registers the connector against the real Compose stack and asserts every
acceptance item: a new outbox row reaches `outbox.event.<aggregate>`, the polling path consumes the
same event, replaying the CDC payload twice leaves one notification delivery, stopping the
connector makes the slot inactive and fires `AwapCdcSlotInactive`, and all rows written during the
stop stream after resume.

```bash
# 1. Main stack with Kafka and a 1s relay (plus Prometheus for the alert assertion)
KAFKA_ENABLED=true OUTBOX_RELAY_INTERVAL_MS=1000 \
  docker compose -f infra/docker-compose.yml up -d --build \
  postgres redis kafka schema-registry backend postgres-exporter prometheus
docker compose -f infra/docker-compose.cdc.yml up -d

# 2. Seed and run
node load-test/seed.mjs
node load-test/cdc-e2e.mjs --output load-test/results/cdc-e2e.json
```

The harness waits up to seven minutes for the 5-minute `AwapCdcSlotInactive` window; use
`--skip-alerts` for a fast local smoke that still checks registration, streaming, dedupe and
resume. The committed baseline and the acceptance mapping live in
[`docs/cdc-cutover-runbook.md`](../docs/cdc-cutover-runbook.md#live-end-to-end-verification-issue-161).
`.github/workflows/cdc-e2e.yml` runs the same command weekly, on demand, and on CDC-related PRs
when the `CDC_E2E_ENABLED` repository variable is `true`.

## Fake webhook target

| Env var | Default | Behaviour |
|---|---|---|
| `PORT` | `9099` | Listen port |
| `LATENCY_MS` | `25` | Artificial latency before responding |
| `FAILURE_RATE` | `0.3` | Deterministic failure pattern (every third request succeeds at 0.3) |
| `FAILURE_STATUS` | `500` | `500` retry path; set `429` to exercise `Retry-After` |
| `RETRY_AFTER_SECONDS` | `1` | `Retry-After` value used for 429 responses |

`GET /health` reports the active configuration so the CI job can assert the target is up.

## Seeding and cleanup

Both seeders use unique slugs per run (`load-<suffix>-<index>`), so repeated runs never collide and
the smoke/full profiles are idempotent. `node load-test/seed-tenants.mjs --tenants 1000 --dry-run`
prints the plan without calling the API.

- Slugs are `load-<suffix>-<index>` where the suffix is `LOAD_TEST_SUFFIX` or a timestamp+pid, so
  repeated runs never collide and the smoke/full profiles are idempotent.
- `load-test/seed.json` holds the seeded ids/token and is ignored by git.
- Tenants cannot be deleted through the API; tear the fixtures down with the stack:

```sql
-- Only for the throwaway load-test database.
DELETE FROM notification_deliveries WHERE tenant_id IN (SELECT id FROM tenants WHERE slug LIKE 'load-%');
DELETE FROM workflow_instances WHERE tenant_id IN (SELECT id FROM tenants WHERE slug LIKE 'load-%');
DELETE FROM tenants WHERE slug LIKE 'load-%';
```

## Scheduling

- `.github/workflows/load-test-nightly.yml` runs the full profile nightly and on demand. The static
  job also executes both harness dry runs; the load job seeds `LOAD_TEST_TENANT_COUNT` (default
  1000) tenants, runs the tenancy suite, evaluates the SLOs into the job summary and asserts RLS in
  Postgres.
- PRs that touch `load-test/**` always run the static checks; the low-VU smoke profile (which boots
  the full Compose stack) runs on PRs only when the `LOAD_TEST_SMOKE_ENABLED` repository variable is
  `true`, and nightly/manual runs always execute the full profile.
- k6 JSON summaries are uploaded as artifacts; a threshold breach fails the job (k6 exits 99).
- k6 runs on the runner (`grafana/setup-k6-action`), so `localhost:8080`/`:9099` resolve to the
  Compose stack. `TENANT_ID`/`ACCESS_TOKEN`/`CSRF_TOKEN` travel from `seed.mjs` through
  `$GITHUB_ENV` into the k6 process; they must not be re-declared with `${{ env.* }}`, which only
  resolves values written in the workflow file and would pass empty credentials.
- The job creates `load-test/results` first: the directory is gitignored, so a fresh checkout has
  no such path and k6 would silently drop its `--summary-export` file.
- `.github/workflows/cdc-benchmark.yml` runs the polling-vs-CDC comparison weekly, on demand, and
  on benchmark-related PRs when `CDC_BENCHMARK_ENABLED=true`. It uploads the raw samples and report
  as the `cdc-benchmark-results` artifact and fails when CDC is registered but emits no samples.

## Coverage caveats

The scenarios treat 401/403/404 as expected responses (`http.expectedStatuses(...)` in the k6
script), so an under-seeded stack still measures latency without tripping `http_req_failed`. Two
flows therefore exercise the request path only:

- `outbox_relay_burst` posts to `/api/v1/workflow-instances` with the `WORKFLOW_DEFINITION_ID`
  exported by `seed.mjs`, which is empty for a freshly seeded tenant, so the call answers 404. Seed
  and publish a workflow definition to drive the outbox relay end to end.
- `document_upload_download` needs the `storage` Compose profile (MinIO) and a CSRF token on the
  presign `POST`; without them the presign answers 401 (missing CSRF token) or 500 (no MinIO).
