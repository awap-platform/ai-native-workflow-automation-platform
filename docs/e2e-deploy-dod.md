# End-to-End Deployment — Definition of Done

This document defines the automated and manual evidence required to consider
the "hello world" end-to-end deploy of the preparation phase complete.

## Goal

A tagged release must build all three images, push them to GHCR, and deploy the
full stack to the staging Kubernetes cluster (`awap-staging`) via Argo CD, with
observability proving a real request end to end.

## Pipeline flow

1. `Release` ([`.github/workflows/release.yml`](../.github/workflows/release.yml))
   bumps the version and creates a `v*` tag on `main`.
2. `CD` ([`.github/workflows/cd.yml`](../.github/workflows/cd.yml)) builds and
   pushes `backend`, `frontend` and `ai-layer` images via
   [`docker-build.yml`](../.github/workflows/docker-build.yml), verifies the
   go-live plan and DoD state (`node scripts/go-live-check.mjs --mode check --env staging`),
   then triggers an Argo CD sync of the
   `awap-staging` application (created by
   [`applicationset.yaml`](../infra/k8s/argocd/applicationset.yaml)) and waits
   for a healthy state. The `--release` gate is promotion-time and is not part
   of the automatic staging sync.
3. Argo CD applies the manifests in [`infra/k8s`](../infra/k8s) (Kustomize) to
   the `awap-staging` namespace.

The Argo CD CLI is installed from the release named by `ARGOCD_VERSION` and its
SHA-256 is checked against the release's `cli_checksums.txt` asset before use.
The `Deploy to Staging` job needs the `ARGOCD_SERVER` and `ARGOCD_AUTH_TOKEN`
secrets. Until both exist, the run emits an `Argo CD not configured` warning
annotation and skips the sync (the images are still built and pushed), so the
acceptance evidence below stays a manual checklist instead of being implied by
a green pipeline.

## Acceptance evidence

Every checked item requires evidence (or a link). Open items must carry `owner:` and `due:` (`YYYY-MM-DD`); CI and [`cd.yml`](../.github/workflows/cd.yml) run `node scripts/go-live-check.mjs --mode check --env staging` to enforce that. Before production promotion run `node scripts/go-live-check.mjs --mode check --env prod --release --require-digest`; it fails while any box remains unchecked, the rehearsal sign-off is not `PASS` or a production overlay image is not digest-pinned. See [`docs/go-live-plan.md`](go-live-plan.md).

- [ ] The `v*` tag exists and the CD run reports `argocd app wait awap-staging --health` as successful — owner: release-engineering | due: 2027-01-15 | check: `node scripts/go-live-check.mjs --mode prereq --env staging`
- [ ] `kubectl -n awap-staging get pods` shows `awap-backend` and `awap-frontend` in `Running` with `2/2` ready for the backend — owner: platform-sre | due: 2027-01-15 | check: cluster smoke
- [ ] The dependency layer is ready: `kubectl -n awap-staging get statefulset/postgres`, `deployment/redis`, `deployment/minio` and `deployment/otel-collector` are Available, and every endpoint in `awap-dependency-endpoints` resolves to a Service (`make k8s-smoke`) — owner: platform-sre | due: 2027-01-15 | check: `make k8s-smoke`
- [ ] No Deployment declares `spec.replicas`; `kubectl -n awap-staging get hpa` owns scaling and all three HPAs report a current replica count — owner: platform-sre | due: 2027-01-15 | check: `node infra/k8s/scripts/validate-overlays.mjs --require-digest`
- [ ] `curl -fsS https://staging.awap.local/actuator/health` returns `{"status":"UP"}` — owner: platform-sre | due: 2027-01-15 | check: HTTP health probe
- [ ] A `TaskService` approve/reject increments `awap_task_decisions_total` (visible at `/actuator/prometheus`) — owner: backend-lead | due: 2027-01-15 | check: manual smoke
- [ ] Prometheus reports the backend target as `UP` (see [`infra/prometheus/prometheus.yml`](../infra/prometheus/prometheus.yml)) — owner: platform-sre | due: 2027-01-15 | check: Prometheus target query
- [ ] Grafana renders the `AWAP Overview` dashboard with non-empty series (see [`infra/grafana/provisioning/dashboards/awap.json`](../infra/grafana/provisioning/dashboards/awap.json)) — owner: platform-sre | due: 2027-01-15 | check: Grafana dashboard check
- [ ] A sample request produces a span in the OTel collector and the trace ID appears in the structured JSON log line (see [`docs/observability-dod.md`](observability-dod.md)) — owner: backend-lead | due: 2027-01-15 | check: `node infra/observability/prove-observability.mjs`

## Verification script

Run against a reachable staging cluster:

```bash
kubectl -n awap-staging get pods
kubectl -n awap-staging get hpa
kubectl -n awap-staging wait --for=condition=Available deployment/awap-backend --timeout=300s
kubectl -n awap-staging wait --for=condition=Ready statefulset/postgres --timeout=300s
make k8s-smoke
curl -fsS https://staging.awap.local/actuator/health
```

> Note: secret material is provisioned from Sealed Secrets/Vault and is never
> committed in plain text (see [`infra/k8s/README.md`](../infra/k8s/README.md)).

## UI/UX programme gates

The release candidate additionally passes the phase-10 gates, all of which run
in the `Frontend`, `End-to-End Tests` or `Observability Checks` jobs:

- `pnpm typecheck`, `pnpm lint`, `pnpm jest`, `pnpm lint:inline`,
  `pnpm lint:colors`, `pnpm budget` and `pnpm build`.
- `node --test scripts/test/check-release-policy.test.mjs` and
  `node scripts/check-release-policy.mjs` (canary stages, thresholds, flag
  expiry, overlay flags and runbook anchors).
- Playwright on the production stack: axe zero critical/serious, zero console
  errors, keyboard journeys, 320–1920 px matrix, 200 % zoom, reduced motion,
  forced colors, JS-disabled and slow-network notices.
- Visual snapshots for route × state × viewport are regenerated and compared.
- Lighthouse budgets with performance ≥ 90, LCP < 2.5 s, CLS < 0.1, TBT < 200 ms
  and an INP warning.
- Prometheus release-guard rules are validated with `promtool` and their tests.
- The `End-to-End Tests` job seeds three identities — tenant A's admin, tenant B's admin and an
  `EMPLOYEE` in tenant A — and runs the live authorization suite
  ([`authorization-live.spec.ts`](../frontend/e2e/authorization-live.spec.ts), `@negative`). It
  requires the stack to be reachable at `E2E_API_URL`, the CSRF endpoint to issue a token and the
  invitation flow to be enabled; the cross-tenant denials are proven against the real backend, not a
  mock (issue 540).

The phase-by-phase evidence map and the global Definition of Done are in
[`ui-ux/programme-completion.md`](ui-ux/programme-completion.md). UAT, the
screen-reader passes and the live rollback drill are process steps and are not
claimed by the pipeline.
