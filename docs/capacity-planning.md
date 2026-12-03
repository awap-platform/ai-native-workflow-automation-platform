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
