# Secret rotation runbook

Issue #188 standardises secret delivery on **External Secrets Operator (ESO) +
Vault**. The committed manifests contain no plaintext and no placeholder
ciphertext. This runbook covers bootstrap, rotation, verification and rollback.

## Source of truth

Vault KV v2 paths:

| Environment | Backend | Infra | DR | Backups |
|---|---|---|---|---|
| dev | `secret/awap-dev/backend` | `secret/awap-dev/infra` | `secret/awap-dev/dr` | `secret/awap-dev/backups` |
| staging | `secret/awap-staging/backend` | `secret/awap-staging/infra` | `secret/awap-staging/dr` | `secret/awap-staging/backups` |
| prod | `secret/awap-prod/backend` | `secret/awap-prod/infra` | `secret/awap-prod/dr` | `secret/awap-prod/backups` |

Required keys:

- backend: `db-url`, `db-user`, `db-password`, `jwt-secret`,
  `minio-access-key`, `minio-secret-key`;
- ai: `service-token`, `actor-secret` (issue #401);
- infra: `minio-root-user`, `minio-root-password`;
- dr: `minio-endpoint`, `minio-access-key`, `minio-secret-key`;
- backups: `encryption-key` (client-side backup and restore encryption).

## AI service token and actor secret rotation

`AI_INTERNAL_TOKEN` (Vault `awap/ai:service-token`) authenticates the AI layer. `AI_ACTOR_SECRET`
(Vault `awap/ai:actor-secret`) signs the per-request actor assertion. They are different secrets and
rotate independently:

1. Write the new value under a `next` property in the same Vault path and roll the ExternalSecret.
2. Deploy the backend first; it accepts the previous actor secret for a 24-hour dual-accept window
   (planned in `awap.ai.actor-previous-secret`). Revert if denial metrics rise.
3. Deploy the AI layer with the new service token. The backend keeps accepting the previous service
   token for the same window.
4. Remove the `previous` property after 24 hours and confirm no `reason=expired` or signature
   failures remain.

## JWT signing key rotation (kid)

Access tokens are signed with the key named by `JWT_ACTIVE_KID` from the multi-key map
`awap.security.jwt.keys` (see [ADR-0013](adr/0013-jwt-lifecycle-and-key-rotation.md)). Rotation is
zero-downtime because verifiers accept any configured `kid`:

1. Generate the next key (`openssl rand -base64 48`) and add it to the backend Vault secret as
   `jwt-key-<n>`. Add the corresponding `JWT_KEY_<N>` `secretKeyRef` (and, if not already present,
   the `jwt-key-<n>` entry in `infra/k8s/base/external-secrets.yaml`) in the rotation PR.
2. Deploy with the new key present but `JWT_ACTIVE_KID` unchanged. Tokens are still signed by the
   old key; verify `awap_jwt_denied_total{reason="unknown_kid"}` stays at zero.
3. Switch `JWT_ACTIVE_KID` to the new `kid` and roll the deployment. New tokens use the new key;
   tokens signed with the old key keep verifying.
4. Keep the old key for at least `access + refresh` TTL (7 days by default), then remove it from the
   secret and the map.
5. Rehearse the switch in staging first: log in, rotate, confirm the existing session still works,
   then confirm a token signed by the retired key is rejected with `reason="unknown_kid"`.

Emergency rotation (suspected leak): perform steps 1 and 3 immediately, then **revoke all refresh
tokens** for the tenant/environment. Access tokens signed by the leaked key remain valid until
their `exp` unless the key is removed; removing the old key invalidates them immediately (users
re-login).

## Backup encryption key rotation

The backup CronJob encrypts dumps with `awap-backups-secret-key` (Vault path
`secret/awap-<env>/backups`, property `encryption-key`, materialised by the ExternalSecret
`awap-backups-secret-key`). The restore drill accepts the current key and, during a rotation
window, the previous key (`BACKUP_ENCRYPTION_KEY_PREVIOUS`) so old artifacts remain restorable.

1. Generate a new key with a high-entropy passphrase, for example `openssl rand -base64 48`.
2. Keep the previous key as `previous-encryption-key` in the same Vault path and expose it to the
   restore drill only as `BACKUP_ENCRYPTION_KEY_PREVIOUS`; this is the documented re-encryption
   window (at least the 90 day backup retention period).
3. Write the new value to `encryption-key` in Vault and force-sync the ExternalSecret:

   ```bash
   kubectl -n awap-<env> annotate externalsecret awap-backups-secret-key \
     force-sync="$(date +%s)" --overwrite
   ```

4. Run one manual backup and restore-drill iteration proving the new key decrypts the newest dump
   and the previous key still decrypts an older dump.
5. After the re-encryption window, remove `previous-encryption-key` from Vault and confirm no
   restore path still needs it.

Escrow and recovery: the encryption key is stored in Vault with the same backup and recovery
procedure as the other DR secrets. Losing every copy of the key makes existing backups
unrecoverable, so the quarterly restore drill decrypts with the current key and the key is
replicated to the DR Vault before the failover runbook is exercised. Never print or commit the
key; the CronJob and restore drill read it from the environment or a secret file only.

## Preventing plain-text secrets before commit (issue #606)

The `Secret management` gap is closed: plain-text secrets are blocked **before** they enter Git,
not only detected after the fact by the CI scan.

- **Install once:** `pnpm install` runs the `prepare` script (`husky`), which wires the repository
  hooks. `.husky/pre-commit` then runs on every commit.
- **What the hook runs:** `gitleaks protect --staged --no-banner --redact --config .gitleaks.toml`
  when `gitleaks` is installed, followed **always** by `node scripts/scan-staged-secrets.mjs --staged`.
  The Node scanner is a dependency-free fallback with the same high-confidence rules as
  `.gitleaks.toml` (YAML/env secret assignments, high-entropy values, PEM private keys) plus the
  Kubernetes plain-text `stringData` rule and quoted YAML/properties/env secret literals from
  `scripts/check-secrets.sh`. It inspects only added lines of staged changes, masks the matched
  value as `[REDACTED]` in its output and exits 1 on any finding, so the commit is aborted.
- **Manual runs:**
  ```bash
  pnpm secrets:staged                 # scan staged changes without committing
  scripts/check-secrets.sh            # whole-tree plain-text check + full-history scan
  node --test scripts/test/scan-staged-secrets.test.mjs
  ```
- **Allowlist:** reviewed fixtures and examples (`tests?/`, `__tests__/`, `e2e/`, `load-test/`,
  `*.example`, `*.snap`, `docs/benchmarks/`, `docs/openapi/`, `docs/knowledge-retrieval.md`,
  `docs/node-retries.md`) are skipped, mirroring `.gitleaks.toml`. Do not widen the allowlist
  without a security review.
- **If the hook blocks a commit:** remove the literal from the staged change and load the value
  from Vault/External Secrets (`secret/awap-<env>/...`, see the tables above). If the value was
  ever pushed or looked like a real credential, rotate it immediately using the rotation steps
  above, then add it to the ExternalSecret rather than to Git. Do not bypass with
  `git commit --no-verify`: the `Secret Scan` CI job runs the same rules against the whole tree
  and remains the authoritative merge gate.
- **CI self-test:** the `Secret Scan` job runs both `scripts/test/gitleaks-rules.test.mjs` and
  `scripts/test/scan-staged-secrets.test.mjs`, so a regression in the hook or fallback rules fails
  the pull request.

## Removed committed development credentials (issue #419)

The repository no longer contains a JWT signing key or usable MinIO defaults:

- the `dev` profile reads `JWT_SECRET`; Compose supplies a local-only placeholder through
  `AWAP_DEV_JWT_SIGNING_KEY`, and [`infra/.env.example`](../infra/.env.example) documents that it
  must be replaced;
- staging and production require `MINIO_ACCESS_KEY` / `MINIO_SECRET_KEY` and fail to start when
  they are unset;
- `DevSecretGuard` refuses to start when the `dev` profile is active outside
  `awap.environment=local` and the signing key is one of the known development placeholders;
- gitleaks now enables the default ruleset plus generic YAML/env secret, high-entropy secret
  assignment and PEM private-key rules. The CI scan runs against the working tree
  (`--no-git`); the pre-commit hook scans staged changes.

The two placeholder values that appeared in Git (`dev-only-secret-...` and the
`awapadmin` / `awapadmin123` MinIO pair) were development-only; staging and production read
`jwt-secret`, `minio-access-key` and `minio-secret-key` from Vault. Any environment that may have
run with the placeholders must rotate `JWT_SECRET` once (see the `kid` procedure above,
followed by revoking all refresh tokens) and rotate the MinIO credentials. History is
intentionally not rewritten: the rotation, not a rebase, removes the risk.

The audit of the remaining candidate locations found no live credentials for this system:
`infra/.env.disabled` (removed; it held a placeholder internal token), `settings/` (branch-protection
and governance JSON only) and `references/` (vendored third-party repositories that are ignored by
Git and never built or deployed).

## Bootstrap

1. Install the External Secrets Operator and its CRDs in the cluster.
2. Enable Vault Kubernetes auth for the `awap-<env>` role and bind the
   `awap-external-secrets` service account in the environment namespace.
3. Seed every key in the table above from the deployment pipeline. Do not write
   plaintext to Git.
4. Apply the overlay; ESO creates `awap-backend-secrets`, `awap-infra-secrets`,
   `awap-dr-secrets` and `awap-backups-secret-key` in the namespace.
5. Run the preflight:

   ```bash
   node infra/k8s/scripts/check-secret-keys.mjs
   ```

## Rotation

Use overlapping credentials where the dependency supports it (for example a
second DB user or MinIO key). Then:

1. Write the new value to the Vault path.
2. Force ESO to reconcile immediately (or wait for the 1h refresh):

   ```bash
   kubectl -n awap-prod annotate externalsecret awap-backend-secrets \
     force-sync="$(date +%s)" --overwrite
   ```

3. Wait for ESO to report `SecretSynced`:

   ```bash
   kubectl -n awap-prod get externalsecret awap-backend-secrets
   ```

4. Roll the workloads so they read the new Secret:

   ```bash
   kubectl -n awap-prod rollout restart deployment/awap-backend
   kubectl -n awap-prod rollout status deployment/awap-backend
   ```

5. Verify the preflight and the health endpoint. For the backend, also verify
   that the old credential is rejected by the dependency (for example a
   connection with the previous DB password fails).

## Pre-deploy key check

[`infra/k8s/scripts/check-secret-keys.mjs`](../infra/k8s/scripts/check-secret-keys.mjs)
renders every overlay and fails when:

- a workload `secretKeyRef` has no matching ExternalSecret `data` entry;
- an ExternalSecret uses `dataFrom` (opaque keys cannot be preflighted).

CI runs it in the `Kubernetes Overlays` job before the kind dry run.

## Rollback

If the dependency rejects the new credential:

1. Restore the previous value in Vault.
2. Force-sync the ExternalSecret and restart the workload.
3. Keep the overlapping credential until the rollback is verified, then remove
   it.

## Rotation cadence

- JWT signing key: at least every 180 days and after any suspected exposure. Follow the
  `kid` procedure above; never replace the only configured key in place.
- Database and MinIO credentials: at least every 90 days.
- DR credentials: at least every 90 days, coordinated with the replication job.
- Any leaked value: rotate immediately, then run a gitleaks full-history scan
  and follow the incident process.
