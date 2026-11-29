# ADR-0014: Kubernetes production hardening (probes, securityContext, NetworkPolicy, ownership)

- **Status:** Accepted
- **Date:** 2026-11-29
- **Issue:** #406
- **Related:** #401 (AI layer isolation), `docs/operations-runbook.md` (O36/O37),
  `docs/release-runbook.md`, `infra/k8s/scripts/validate-overlays.mjs`

## Context

The manifests rendered and deployed, but they were not production-safe:

- liveness and readiness used the **aggregate** `/actuator/health`, so a database, Redis or Kafka
  blip failed liveness on every replica and turned a partial degradation into a restart storm;
- there was no startup probe, so a slow Flyway migration could be killed;
- no pod/container `securityContext`, no ServiceAccount hardening and no read-only root filesystem;
- the only NetworkPolicy was the AI-layer ingress from #401, and nothing stopped a compromised
  frontend from reaching Postgres or the AI layer;
- Deployments declared `replicas` **and** an HPA owned the scale, so two controllers fought;
- images used mutable tags (`latest` in base, environment tags in overlays);
- no CI policy enforced any of the above.

## Decision

1. **Probe separation.** `management.endpoint.health.group.liveness` includes only `ping`;
   readiness includes `db,redis,kafka,outboxRelay,aiLayer`. Every Deployment gets a startup probe
   (30 × 5 s = 150 s for migrations), a liveness probe against the process-only endpoint and a
   readiness probe against the dependency-aware endpoint. Frontend health routes
   `/api/health/live` and `/api/health/ready` were added; the AI layer already exposed
   `/api/v1/health/{live,ready}`.
2. **Pod Security Standard `restricted`.** Every pod runs as UID/GID 10001 with
   `runAsNonRoot`, `seccompProfile: RuntimeDefault`, `allowPrivilegeEscalation: false`,
   `readOnlyRootFilesystem: true` and `capabilities.drop: [ALL]`. Writable paths are explicit
   `emptyDir` mounts: `/tmp` (plus `/app/.next/cache` for the frontend); the JVM heap dump path and
   Python bytecode/cache locations point at `/tmp`.
3. **No API identity.** Each workload has a dedicated ServiceAccount with
   `automountServiceAccountToken: false`; none calls the Kubernetes API.
4. **NetworkPolicy per Service.** A namespace-wide default-deny ingress is followed by explicit
   allows: ingress-controller → frontend/backend, frontend → backend, monitoring → backend, and
   backend → AI layer. The `/ai` ingress path is removed so the AI layer stays internal-only
   (#401). The validator fails when a Service has no matching NetworkPolicy.
5. **HPA is the only replica owner.** `spec.replicas` is removed from the base Deployments and the
   overlay replica patches are removed; overlays tune `minReplicas`/`maxReplicas` only.
6. **Drain before exit.** `terminationGracePeriodSeconds: 30` and a `preStop: sleep 5` hook.
7. **Immutable image policy.** Base manifests use the `bootstrap` placeholder and overlays use the
   environment tag or a `@sha256:` digest; `:latest` is always rejected. The validator accepts a
   `--require-digest` mode so the release pipeline can require digests once it writes them.
8. **CI gate.** `infra/k8s/scripts/validate-overlays.mjs` now checks probes, securityContext,
   ServiceAccount/automount, lifecycle, writable mounts, HPA ownership, NetworkPolicy coverage,
   Pod Security labels, the `/ai` ingress rule and image immutability. Its Node tests cover the
   positive and negative fixtures and run in the `Kubernetes Overlays` job; the job already runs
   kubeconform and a kind server-side dry run.

## Known limitations / follow-ups

- **Digest values are not committed yet.** This repository builds images in CI but has no
  registry-push step that emits digests; overlays therefore keep the immutable environment tags.
  `--require-digest` and the ADR document the contract, and `docs/release-runbook.md` records the
  release step that must switch the overlays to digests. Until then, T07-H04 is enforced as
  "no `latest`, environment tag or digest only".
- **Egress policies are deferred.** A default-deny egress policy needs the full dependency
  inventory (Postgres, Redis, Kafka, MinIO, OTel, Vault, LLM providers, webhook targets). Ingress
  isolation already blocks the lateral-movement cases; egress allowlists are tracked with #409.
- **No live chaos evidence in this PR.** The kind job performs a server-side dry run and
  metrics-server check; killing a live database and observing zero restarts (T07-H08) requires a
  long-running environment and is recorded as a staging rehearsal step in the runbook.

## Consequences

- A dependency outage removes a pod from the load balancer instead of restarting it; a slow
  migration is no longer killed by liveness.
- A compromised container cannot write to its image, escalate privileges, or reach the Kubernetes
  API, and cannot talk to services it does not need.
- Scaling has one owner, so HPA decisions are not overwritten by the Deployment spec.
- The overlay validator now fails CI on the exact regressions this ADR lists.
