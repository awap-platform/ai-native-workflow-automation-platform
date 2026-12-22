# Go-Live Rehearsal — 2026-12-22

Issue #664 | Environment: `staging` (`liveCluster: false`) | Timestamp: `2026-12-22T01:59:02.729Z` | Sign-off: `platform-sre` (`BLOCKED_ON_SECRETS`) | Evidence: [`go-live-rehearsal.json`](go-live-rehearsal.json)

| Check | Status | Notes |
|---|---|---|
| Plan links & anchors | PASS | All required runbooks and evidence files resolve |
| Rollback evidence gate | PASS | [`canary-drill.json`](canary-drill.json) passes validation |
| Staging overlay tags | PASS | No `:latest` tag or `managed.invalid` placeholder |
| DoD ownership & dates | PASS | Open items in [`../../e2e-deploy-dod.md`](../../e2e-deploy-dod.md) carry `owner:` and `due:` |
| Production rehearsal guard | PASS | `--mode rehearsal` rejects `prod` and `awap.example.com` |
| Argo CD credentials | BLOCKED | `ARGOCD_SERVER` and `ARGOCD_AUTH_TOKEN` unset |
| Staging endpoint & Vault | BLOCKED | `TARGET_ENDPOINT` and `VAULT_ADDR` unset |

Re-run `node scripts/go-live-check.mjs --mode rehearsal --env staging` once the GitHub `staging` environment secrets are provisioned and record the live sync revision before running `--release`.
