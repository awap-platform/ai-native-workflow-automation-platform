# Capacity planning

Issue #187 makes the HPA effective: every workload now declares CPU/memory
requests and limits, the HPA has scale-up/down behavior, and disruptions are
bounded by PodDisruptionBudgets and topology spread.

## Resource budget

| Workload | CPU request | CPU limit | Memory request | Memory limit |
|---|---:|---:|---:|---:|
| backend | 250m | 1 | 512Mi | 1Gi |
| frontend | 100m | 500m | 256Mi | 512Mi |
| ai-layer | 200m | 1 | 512Mi | 1Gi |

Requests are the HPA denominator: a CPU utilization target of 70% is 70% of
the request, not of the node. Limits leave headroom for bursts while keeping
OOM kills and throttling observable.

## Local capacity measurements (issue #747)

These numbers are measured on one local reference host, not a production promise. Host:
12 logical CPUs, 30 GiB RAM (Docker reports 12 CPUs and 30.55 GiB), Linux, the Compose
`full` profile running on commit `3d1f6962da3e9003c4a95ce45045db5ff65e217f` on 2027-01-02.
The seeded tenant (`awap-local`) is the only load tenant; no production data is used.

### Methodology

- Runner: `load-test/capacity-run.mjs`, Node 26 built-in fetch, no external k6 binary.
- Traffic mix: authenticated GET `/api/v1/workflow-instances`, `/api/v1/tasks`,
  `/api/v1/notifications`, `/api/v1/analytics/summary` and `/api/v1/documents`, rotated per
  request with fixed concurrency for the measured duration. A 2 to 3 second uncounted
  warmup runs first because cold JIT and connection pools distort the first samples.
- Latency is wall-clock client time per request in milliseconds; throughput is completed
  requests divided by measured elapsed time; error rate counts every non-2xx or transport
  failure.
- Resources are sampled every 1 to 2 seconds with `docker stats --no-stream` for backend,
  frontend, postgres, redis, kafka and ai-layer, and with `pg_stat_activity` for PostgreSQL
  connection states. CPU percentages may exceed 100% because they are summed across cores.
- Each result JSON records commit, timestamp, hardware, concurrency, duration, warmup,
  percentiles, status counts, per-service CPU/memory samples and database connections.
  The files are committed under `docs/benchmarks/2027-01-02-local-{baseline,peak,overload}.json`.

### Measured results

| Scenario | Concurrency | Duration (warmup) | Requests | Throughput | p50 / p95 / p99 (ms) | Error rate |
|---|---:|---:|---:|---:|---|---:|
| baseline | 4 | 12s (2s) | 10,221 | 851.61 req/s | 4 / 8 / 11 | 0 |
| peak | 32 | 15s (3s) | 29,338 | 1,954.82 req/s | 16 / 29 / 37 | 0 |
| overload | 64 | 10s (2s) | 20,088 | 2,006.19 req/s | 30 / 61 / 80 | 0 |

Average sampled resources during each run:

| Scenario | backend CPU % / MiB | postgres CPU % / MiB | redis CPU % / MiB | kafka CPU % / MiB | frontend CPU % / MiB | ai-layer CPU % / MiB | DB connections |
|---|---|---|---|---|---|---|---:|
| baseline | 506.46 / 1032 | 22.64 / 55 | 4.43 / 6 | 15.78 / 951 | 4.81 / 58 | 0.21 / 146 | 9 |
| peak | 636.28 / 1118 | 44.87 / 58 | 9.83 / 6 | 20.98 / 963 | 0.00 / 58 | 12.50 / 146 | 9 |
| overload | 594.93 / 1139 | 43.42 / 58 | 10.41 / 6 | 55.19 / 971 | 0.16 / 58 | 0.24 / 146 | 9 |

Overload also bursts 20 wrong-password login attempts from the same client IP: 7 answered
401 and 13 answered the typed 429 (`status: 429`, `title: Too Many Requests`); no
unexpected 5xx occurred, readiness returned `200 UP` afterwards, and the workflow
instance id snapshot was unchanged (no data corruption). The database showed 2 active,
6 idle and 1 idle-in-transaction connection at that sample.

### Thresholds and gate

`scripts/load-result.mjs` validates the result schema, rejects missing scenarios,
non-monotonic percentiles, status counts that do not cover every request, zero
throughput with traffic, missing per-service metrics or an empty database connection
sample, and fails closed when an overload result lacks typed 429/503 responses, has
unexpected 5xx, loses readiness or fails the data-integrity snapshot. Thresholds for the
local reference host:

| Scenario | p95 | max error rate | min throughput |
|---|---:|---:|---:|
| baseline | 500 ms | 0.01 | 300 req/s |
| peak | 2000 ms | 0.02 | 1000 req/s |
| overload | 5000 ms | 0.50 | 1000 req/s |

A threshold breach prints `THRESHOLD REGRESSION <metric> regression: actual ..., limit ...`
and exits 1; it is never silently ignored.

### Reproduce

```sh
# Copy infra/.env.example to infra/.env and set AI_INTERNAL_TOKEN and AI_ACTOR_SECRET locally
# (never commit those values), then start the full stack.
make up

node load-test/capacity-run.mjs --scenario baseline --concurrency 4 --duration 12 --warmup 2 \
  --output docs/benchmarks/2027-01-02-local-baseline.json
node load-test/capacity-run.mjs --scenario peak --concurrency 32 --duration 15 --warmup 3 \
  --output docs/benchmarks/2027-01-02-local-peak.json
node load-test/capacity-run.mjs --scenario overload --concurrency 64 --duration 10 --warmup 2 \
  --output docs/benchmarks/2027-01-02-local-overload.json
node scripts/load-result.mjs --result docs/benchmarks/2027-01-02-local-peak.json
```

### Caveats

- The host shares CPUs and memory with the Docker daemon and other local processes; absolute
  throughput is not comparable to CI runners or production nodes.
- The traffic mix is read-heavy on five authenticated GET endpoints. Write-heavy paths,
  Kafka consumer lag and AI provider latency are covered by the nightly k6 load suite and
  the Copilot evaluation suite, not by these numbers.
- Backend CPU above 100% is summed across host cores and reflects a single JVM using several
  cores; container CPU limits apply only on Kubernetes.
- Re-run all three scenarios on the same host and commit when changing thresholds; do not
  edit a result JSON by hand.

## Dependency layer (issue #420)

ADR-0019 decides managed versus in-cluster per dependency. The application always resolves the
stable Service names from `infra/k8s/platform/endpoints`; staging/production ExternalName Services
point at the managed endpoints.

| Dependency | dev / kind | staging / prod | CPU / memory request (dev) | Storage |
|---|---|---|---|---|
| PostgreSQL | StatefulSet, 1 replica | managed HA | 100m / 256Mi | 1 Gi `standard` (dev) |
| Redis | Deployment, 1 replica | managed | 50m / 64Mi | `emptyDir` (dev) |
| MinIO / object storage | Deployment, 1 replica | managed bucket | 100m / 256Mi | 5 Gi `standard` (dev) |
| OTel collector | Deployment, 1 replica | managed collector | 50m / 128Mi | – |
| Kafka / OpenSearch / Prometheus / Grafana / Vault / Debezium | managed `ExternalName` | managed | – | provider-managed |

Storage classes: dev/kind uses `standard` (local-path provisioner); staging/production use the
provider classes (`gp3`, `premium-rwo` or equivalent) with encryption at rest. Managed services
carry their own backup/restore and HA policy.

Capacity alerts:

- PVC usage above 80% for 15 minutes:
  `kubelet_volume_stats_used_bytes / kubelet_volume_stats_capacity_bytes > 0.8`; page at 90%.
- PostgreSQL connections above 80% of `max_connections`.
- Redis `evicted_keys > 0` or `used_memory` above 80% of the limit.
- Managed Kafka consumer lag and OpenSearch JVM heap (85%) are owned by the platform SLOs.

## Container image sizing (issue #407)

All three images run as UID 10001 and declare an image `HEALTHCHECK` (Compose/Swarm; Kubernetes
uses the probes from ADR-0014).

| Image | Runtime sizing | Healthcheck | Writable paths |
|---|---|---|---|
| backend | `-XX:MaxRAMPercentage=75 -XX:InitialRAMPercentage=40 -XX:+ExitOnOutOfMemoryError -XX:+UseContainerSupport` | `/app/healthcheck.sh` → liveness, 15s interval, 60s start period | `/tmp` (heap dump) |
| frontend | Node default heap (~50% of the 512Mi limit); `NEXT_TELEMETRY_DISABLED=1` | `GET /api/health/ready`, 10s interval, 20s start period | `/tmp`, `/app/.next/cache` |
| ai-layer | `UVICORN_WORKERS=1` by default; `FORWARDED_ALLOW_IPS` defaults to loopback | `GET /api/v1/health/ready`, 10s interval, 20s start period | `/tmp` (bytecode/cache disabled) |

With the 1Gi backend limit, the 75% ceiling gives a ~768Mi heap. The remaining ~256Mi covers
metaspace, thread stacks, code cache and the MinIO/HTTP clients; `ExitOnOutOfMemoryError` turns a
heap exhaustion into a logged, restartable failure instead of a silent SIGKILL. The backend
readiness group (db/redis/kafka/outboxRelay/aiLayer) is intentionally **not** part of the image
healthcheck, so a dependency outage does not restart containers.

The AI layer keeps one worker until #408 moves the actor nonce and rate-limit state to Redis. Two
workers would double the in-process stores and weaken single-use actor assertions; after #408,
raise `UVICORN_WORKERS` to 2 and re-check the 512Mi request / 1Gi limit against the load test.

High/critical image CVEs are scanned in the Docker Build workflow with Trivy (`scan-type: image`,
`ignore-unfixed`, `.trivyignore` for accepted findings). The image scan is report-only; the
SBOM/filesystem Trivy job owns the merge gate and its baseline, and base-image fixes arrive through
Renovate.

## HPA

| Environment | Backend | Frontend | AI layer |
|---|---|---|---|
| dev | 1–3 | 1–3 | 1–2 |
| staging | 2–6 | 2–4 | 1–3 |
| prod | 3–12 | 3–8 | 2–6 |

Behavior (all environments, defined in `infra/k8s/base/hpa.yaml`):

- scale up: 30s stabilization, at most +100% or +2 pods per 30s;
- scale down: 300s stabilization, at most -50% per 60s.

The longer scale-down window prevents thrashing after a short traffic spike.

## Disruption budget and spread

- `awap-backend-pdb`, `awap-frontend-pdb`, `awap-ai-layer-pdb` keep
  `minAvailable: 1` (prod: `2` for backend/frontend/AI).
- Every Deployment has a `topologySpreadConstraints` with `maxSkew: 1` on
  `topology.kubernetes.io/zone` and `ScheduleAnyway`, so replicas spread across
  zones when possible without blocking scheduling during a zone shortage.

## Prerequisites

The HPA requires metrics-server. The CI kind job installs it and then runs:

```bash
node infra/k8s/scripts/validate-overlays.mjs --metrics
```

A cluster without metrics-server reports `FAIL: metrics-server is not available`
instead of silently keeping the HPA at its minimum.

## Proving scale-out and scale-in

```bash
# Static proof: every HPA has a CPU target and scale behavior.
node load-test/hpa-scale.mjs --dry-run

# Cluster proof (needs metrics-server and the dev overlay applied):
node load-test/hpa-scale.mjs --cluster --namespace awap-dev
```

The cluster run creates a busybox load pod against `awap-backend`, polls the HPA
until the replica count rises, deletes the load, and polls until it returns to
the minimum. The node:test suite covers the replica math, direction, validation
and the polling/cleanup paths with a fake kubectl.

## Review cadence

- Monthly: compare requests/limits with real usage and VPA recommendations.
- Quarterly: revisit HPA bounds with load-test results and traffic forecasts.
- After every incident: check whether throttling, OOMKilled or PDB disruptions
  contributed, and adjust the budget through this document.

## Phase 10 performance budgets

The release-readiness phase adds client-side ceilings that the HPA does not
cover:

| Signal | Budget | Where enforced |
|---|---:|---|
| Route JavaScript (gzip) | ≤ 250 KB | `pnpm budget` |
| Lighthouse performance | ≥ 90 | `.github/lighthouse/lighthouserc.json` |
| LCP | < 2.5 s | Lighthouse + canary policy |
| CLS | < 0.1 | Lighthouse + canary policy |
| TBT | < 200 ms | Lighthouse + canary policy |
| INP | ≤ 200 ms | Lighthouse warning + canary policy |

RUM adds no third-party request and no server-side compute beyond one log line
per sample; the ingest route is flag-gated and returns 204. When the flag is
enabled in staging/prod, the additional log volume is a few hundred bytes per
navigation and is accounted for by the frontend replica budget (256 MiB
request / 512 MiB limit).
