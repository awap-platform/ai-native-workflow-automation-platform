# Production Go-Live Plan

Defines entry/exit criteria, prerequisites, cutover, rollback and owners for production releases, enforced by [`scripts/go-live-check.mjs`](../scripts/go-live-check.mjs) so a skipped Argo CD sync cannot imply a deploy.

## Entry criteria
- CI green on `main`, `v*` tag created, and signed SBOMs attached ([`release.yml`](../.github/workflows/release.yml)).
- During promotion, pin pushed image digests in [`overlays/prod`](../infra/k8s/overlays/prod/kustomization.yaml) per [`release-runbook.md`](release-runbook.md#image-digest-pinning-issue-406) so overlays pass `validate-overlays.mjs --kubeconform --require-digest`.
- Rollback drill passes (`check-canary-evidence.mjs`): [`canary-drill.json`](release/evidence/canary-drill.json) / [`2026-11-24-canary-drill.md`](release/evidence/2026-11-24-canary-drill.md).
- Staging rehearsal recorded (currently `PENDING` human sign-off): [`go-live-rehearsal.json`](release/evidence/go-live-rehearsal.json) / [`2026-12-22-go-live-rehearsal.md`](release/evidence/2026-12-22-go-live-rehearsal.md).
- DoD in [`e2e-deploy-dod.md`](e2e-deploy-dod.md) has owned/dated open items (`--mode check` in CI and [`cd.yml`](../.github/workflows/cd.yml)) and zero open items before production promotion (`--mode check --env prod --release --require-digest`).

## Exit criteria
- `argocd app wait awap-prod --health` succeeds for the promoted digest (no skipped sync in [`cd.yml`](../.github/workflows/cd.yml)).
- Pods are `Running`/`Ready`, HPAs own scaling, `GET /actuator/health` returns `{"status":"UP"}`, Prometheus/Grafana/traces are live.
- Canary stages (`5% -> 25% -> 100%`) meet [`release-runbook.md`](release-runbook.md) thresholds with zero DLQ growth; on-call signs off.

## Environment, secret and DNS prerequisites
| Area | Staging | Production | Source / Secret path |
|---|---|---|---|
| Namespace & overlay | `awap-staging` / [`overlays/staging`](../infra/k8s/overlays/staging/kustomization.yaml) | `awap-prod` / [`overlays/prod`](../infra/k8s/overlays/prod/kustomization.yaml) | [`applicationset.yaml`](../infra/k8s/argocd/applicationset.yaml) |
| Ingress host & TLS | `staging.awap.local` / `awap-staging-tls` | `awap.example.com` / `awap-prod-tls` | DNS A/CNAME + TLS secret |
| Managed deps | `*.managed.staging.awap.example` | `*.managed.prod.awap.example` | ExternalName CNAMEs (no `managed.invalid`) |
| Vault KV v2 | `secret/awap-staging/{backend,infra,dr}` | `secret/awap-prod/{backend,infra,dr}` | ESO `SecretStore/awap-vault` ([`secret-rotation.md`](secret-rotation.md)) |
| Release bot | Repo-wide | Repo-wide | `RELEASE_PLEASE_APP_ID` + `RELEASE_PLEASE_PRIVATE_KEY` or `RELEASE_PLEASE_TOKEN` |
| Argo CD secrets | `staging` GitHub Environment | `prod` GitHub Environment | `ARGOCD_SERVER`, `ARGOCD_AUTH_TOKEN`, `TARGET_ENDPOINT`, `VAULT_ADDR` |

### Argo CD secrets path
[`cd.yml`](../.github/workflows/cd.yml) skips sync with a warning when `ARGOCD_SERVER` or `ARGOCD_AUTH_TOKEN` is missing. Add both (plus `TARGET_ENDPOINT`, `VAULT_ADDR`) to GitHub Environments `staging` and `prod`, then run:
```bash
node scripts/go-live-check.mjs --mode prereq --env staging
node scripts/go-live-check.mjs --mode rehearsal --env staging --out docs/release/evidence/go-live-rehearsal.json
node scripts/go-live-check.mjs --mode prereq --env prod --release --require-digest
```
`--mode rehearsal` refuses production targets (`prod`, `awap.example.com`, `*.prod.*`). [`cd.yml`](../.github/workflows/cd.yml) runs `--mode check --env staging` on every CD run and before `argocd app sync awap-staging`; the staging sync needs only `ARGOCD_SERVER` and `ARGOCD_AUTH_TOKEN`, while `--mode prereq` and `--mode rehearsal` also read `TARGET_ENDPOINT` and `VAULT_ADDR`. The `--release` gate is promotion-time: run it with `--require-digest` before the production promotion, once the DoD items are ticked and the production overlay is digest-pinned.

## Migration, data cutover and rollback plan
1. **Backup:** Confirm PostgreSQL dump and continuous WAL archiving meet RPO <= 15 min ([`dr-runbook.md`](dr-runbook.md)).
2. **Migrate:** Run expand-only Flyway migrations before shifting traffic so rollback images stay compatible.
3. **CDC cutover:** Follow dual-run, lag checks and reconciliation in [`cdc-cutover-runbook.md`](cdc-cutover-runbook.md).
4. **Promote:** Pin digests, sync via Argo CD, verify `/actuator/health`, Prometheus, Grafana and login/task smoke.
5. **Rollback (RTO < 30 min):** Freeze promotion, run `argocd app rollback awap-<env> <previous-revision>` (or revert digest commit), verify recovery per [`release-runbook.md#rollback-runbook-rto--30-minutes`](release-runbook.md#rollback-runbook-rto--30-minutes) and [`operations-runbook.md#o35--release-guard-and-rollback`](operations-runbook.md#o35--release-guard-and-rollback).

## Communication plan and on-call readiness
- **T-24h / T+0:** Announce window, tag, digests and rollback owner; start bridge with primary/secondary on-call ([`incident-response-runbook.md`](incident-response-runbook.md)).
- **During cutover / exit:** Post 30-min updates if degraded; publish final health, Argo CD revision and follow-up links on exit.
- **On-call gate:** Confirm hand-over, alert route and fallback channel match [`canary-drill.json`](release/evidence/canary-drill.json).

## Sign-off owners
| Role | Owner | Responsibility | Status |
|---|---|---|---|
| Release engineering | `release-engineering` | Tag, SBOM, release gate, DoD check | Pending live creds |
| Platform / SRE | `platform-sre` | Argo CD secrets, Vault/ESO, DNS/TLS, overlays | Pending live creds |
| Backend | `backend-lead` | Flyway compatibility, API health | Ready |
| Frontend | `frontend-lead` | Bundle, E2E, RUM vitals gate | Ready |
| Security | `security-owner` | Secret scan, SBOM signatures, non-root checks | Ready |
| Incident commander | `on-call-primary` | Alert route, canary watch, rollback trigger | Pending window |
