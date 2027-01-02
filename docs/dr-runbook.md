# Backup, disaster recovery and failover runbook

## Objectives

| Metric | Target | Verification |
|---|---|---|
| RPO (PostgreSQL) | ≤ 15 minutes | Continuous WAL archiving to object storage; measured by `scripts/pitr-drill.sh` and checked by `scripts/dr-verify.sh`; `scripts/restore-drill.sh` reports the restore point |
| RTO | ≤ 4 hours | Restore drill measures wall-clock restore time |
| Drill cadence | Every 3 months (plus automated weekly job) | `.github/workflows/restore-drill.yml`, drill evidence recorded in `docs/release/evidence/` |

## PostgreSQL: continuous PITR + daily full backup

- **Daily full backup:** `infra/k8s/base/pg-backup-cronjob.yaml` runs `pg_dump --format=custom` at
  01:00 UTC and uploads `awap-<timestamp>.dump.gz` to the MinIO bucket `awap-postgres-backups` with
  a 90-day bucket retention.
- **Continuous WAL archiving (PITR):** the dev Kubernetes StatefulSet runs PostgreSQL with
  `archive_mode=on`, `wal_level=logical`, `archive_timeout=300` and a fail-fast `archive_command`
  that stages completed segments, while the `wal-shipper` sidecar copies them to the versioned,
  SSE-S3 encrypted MinIO prefix `awap-postgres-backups/wal/` (never pod-local storage alone).
  Staging/prod use the managed PostgreSQL continuous backup / point-in-time recovery feature with
  the provider settings below. Those managed provider settings live outside this repository; they
  are operational requirements verified by `scripts/dr-verify.sh` and the PITR drill evidence, not
  repository-enforced configuration. The 300 second archive timeout bounds the worst-case WAL
  switch interval and RPO below the 15 minute target.

## PITR configuration matrix

| Environment | Mechanism | Implementation state / settings | RPO bound |
|---|---|---|---|
| dev | in-cluster StatefulSet WAL archive to MinIO | `infra/k8s/platform/dev/postgres.yaml`: `archive_mode=on`, `wal_level=logical`, `archive_timeout=300`, `archive_command` to `/wal-archive`, `wal-shipper` to `awap-postgres-backups/wal/` with versioning and SSE-S3 | 300 s archive timeout, ≤ 15 min target |
| staging | managed PostgreSQL continuous backup/PITR | managed provider requirement (configured outside the repository, verified by `scripts/dr-verify.sh`): `archive_mode=on`, `archive_timeout=300`, continuous backup/PITR enabled, WAL retention ≥ 7 days, SSE encrypted storage | ≤ 15 min |
| prod | managed PostgreSQL continuous backup/PITR | managed provider requirement (configured outside the repository, verified by `scripts/dr-verify.sh`): `archive_mode=on`, `archive_timeout=300`, continuous backup/PITR enabled, WAL retention ≥ 14 days, cross-region encrypted storage | ≤ 15 min |

Verification: `scripts/dr-verify.sh` asserts `archive_mode=on`, `archive_timeout` ≤ 900 and WAL
archive lag within `WAL_ARCHIVE_LAG_MAX_SECONDS` (default 900). The upload/read-back path is
exercised by `scripts/wal-archive-job.sh <wal-file>` against the durable prefix.

## PITR RPO measurement drill (issue 637)

`scripts/pitr-drill.sh` proves the RPO target instead of printing an assumption. It starts a
throwaway PostgreSQL source with WAL archiving enabled, takes a physical base backup, seeds
timestamped canary rows before and after a chosen UTC target timestamp, archives the WAL, restores
the base backup plus WAL to the target timestamp in a second throwaway container, and queries the
canary boundary after promotion.

Procedure:

1. Run `scripts/pitr-drill.sh --evidence-dir docs/release/evidence --commit "$(git rev-parse --short=12 HEAD)" --run-id "$GITHUB_RUN_ID"`.
2. The drill selects only UTC ISO-8601 `Z` timestamps. Base-backup selection chooses the latest
   base backup at or before the target, and the target must fall inside the retained WAL window
   (before, inside and after range checks fail clearly).
3. After restore it asserts at least one seeded before-target row exists, at least one
   after-target row was seeded, no after-target row is restored, and the last restored before-target
   row is measurable. Measured RPO is the target timestamp minus the latest restored canary row.
4. The threshold is 900 seconds (15 minutes). A measured value above 900 fails with an alertable
   non-zero exit; exactly 900 passes.
5. JSON and Markdown evidence are written to `docs/release/evidence/` with the file name
   `pitr-rpo-<UTC timestamp>-<commit12>-run<run id>.{json,md}` (and uploaded as a CI artifact when
   run from the workflow), including target time, last restored row, RPO seconds, threshold, base
   backup, WAL segment count, canary counts, commit and run id.

Acceptance threshold: measured RPO ≤ 900 seconds with the boundary rows asserted. A shortfall above
the threshold, an unreadable/missing archive, an out-of-window target or a vacuous seed fails the
drill. Tests: `scripts/test/pitr-drill.test.mjs` (`PitrTimestampSelectionTest`,
`RpoMeasurementTest`, `PitrDrillTest`).

## RTO measurement and acceptance gate (issue 638)

`scripts/restore-drill.sh` measures end-to-end recovery time from before the throwaway restore
target container is prepared until the restored database passes readiness and Flyway validation,
not just `pg_restore` duration. A timer that ends before readiness or validation is confirmed fails
rather than reporting a misleading low number; zero or negative durations are refused.

- Acceptance gate: measured RTO must be ≤ 14400 seconds (4 hours). Exactly 14400 passes; 14401
  fails with `restore-drill: ALERT measured RTO ... exceeds the 14400s (4 hour) target`.
- The drill resolves the newest custom-format dump (`.`/`./backups`), validates it with
  `pg_restore --list`, restores into a throwaway PostgreSQL container on port 55432, records the
  fixture size in bytes and restored table row count, validates the schema with Flyway through the
  backend image, and emits JSON + Markdown evidence.
- Evidence is written append-only under `docs/release/evidence/` with file name
  `restore-rto-<UTC timestamp>-<commit12>-run<run id>.{json,md}`. A second run in the same second
  gets a `-2` suffix and never overwrites earlier evidence. The JSON contains `rtoSeconds`,
  `thresholdSeconds`, `fixtureSizeBytes`, `fixtureRowCount`, `commit`, `runId`, the projection
  fields and `passed`; the Markdown summary carries the measurement and methodology reference.
- Scale factor and production projection: the local fixture is a fixed test database, not a
  production-sized copy. Evidence records the fixture size and projects production restore time
  with a linear byte-size ratio to the documented 100 GiB production reference and a 2x safety
  factor (`ceil(rtoSeconds * productionReferenceBytes / fixtureSizeBytes * 2)`). This is a planning
  estimate only; replace the reference size with the measured production database size when it is
  available and re-run the drill.
- Manual run: `scripts/restore-drill.sh --backup-file path/to/dump --db-url jdbc:postgresql://localhost:5432/awap_restore`.
  Override `BACKEND_IMAGE`, `COMMIT`, `RUN_ID`, `EVIDENCE_DIR` and `RTO_THRESHOLD_SECONDS` as needed.
  Tests: `scripts/test/restore-drill.test.mjs` (`RestoreDrillTimerTest`, `RtoThresholdTest`,
  `RestoreDrillEvidenceTest`).

Restore-script correctness (issue 640): backup integrity is checked with `pg_restore --list`
(same image major version) instead of `gzip -t`, so custom-format dumps compressed by `pg_dump`
are accepted and empty/truncated/garbage files fail with a corrupt-backup alert. `pg_restore`
receives the custom-format stream and any non-zero exit fails the drill. Flyway validation runs
through the validation container with `--add-host host.docker.internal:host-gateway` and only its
exit status decides success (stdout/stderr are captured; no unconditional success marker is
printed). The cleanup trap removes the throwaway container on success, failure, INT and TERM. The
script test harness is `scripts/test/restoreDrillScript.test.mjs` (argument parsing and usage exit
code 2, backup resolution, custom-format validation, restore failure, readiness/start failures,
validation success/failure, host mapping, cleanup on success/INT/TERM and password secrecy).

## Erasure window enforcement on restore (issue 655)

A restore or PITR target before a tenant's latest completed erasure would resurrect deleted data.
The erasure watermark is the maximum of `erasure_evidence.erased_at` and
`tenant_deletion_evidence.deleted_at` for the tenant (both append-only).

- Query the watermark for the restore tooling:
  `curl -fsS -H "Authorization: Bearer $TOKEN" "https://awap.example.com/api/v1/platform/erasure-window/$TENANT_ID" > erasure-window.json`
  (requires `SYSTEM_ADMIN`; response `{tenantId, minimumRestorePoint}`).
- `scripts/restore-drill.sh` calls `scripts/restore-window-check.mjs` before decryption and restore.
  The restore timestamp comes from `RESTORE_TIMESTAMP` (strict UTC `Z` instant), a
  `<backup>.metadata.json` sidecar (`restorePoint` or `createdAt`), or the backup file timestamp.
  With `ERASURE_WINDOW_FILE` set, a target before `minimumRestorePoint` fails the drill with
  `restore-drill: ALERT restore window check failed` before anything is restored.
- Fail-closed metadata: set `ERASURE_WINDOW_REQUIRED=1` for production restores. When the tenant has
  prior erasure requests and no completed erasure evidence is recorded, the check refuses the
  restore (`ERASURE_METADATA_MISSING`) instead of assuming there was no erasure.
- Audited override (disaster recovery only): set `RESTORE_WINDOW_ALLOW_OVERRIDE=1`,
  `RESTORE_WINDOW_OVERRIDE_ACTOR`, `RESTORE_WINDOW_OVERRIDE_REASON` and
  `RESTORE_WINDOW_OVERRIDE_AUDIT_FILE`. The decision is allowed only after the audit JSONL record is
  appended, and it carries a `PENDING` re-erasure follow-up id. The backend equivalent
  (`ErasureWindowService.check` with `RestoreOverrideRepository`) writes the append-only
  `restore_override_audit` row and the `re_erasure_followups` row; an override without the follow-up
  or whose audit write fails is refused. The mandatory re-erasure must be executed for the tenant
  and the follow-up marked `COMPLETED` (`RestoreOverrideRepository.markFollowUpCompleted`) before the
  incident is closed.
- Verification job: `scripts/restore-window-audit.mjs --backup-dir backups --erasure-window-file
  erasure-window.json --require-metadata --metrics-out restore-window-metrics.prom` scans backup
  metadata age against the erasure window, reports every violation and emits
  `awap_restore_window_violations_total` and `awap_restore_window_backups_scanned_total`. The
  `Restore Drill` workflow runs it after the drill when the optional
  `DRILL_ERASURE_WINDOW_JSON` secret is configured and uploads the gauges.
- Tests: `RestoreWindowCheckTest`, `ErasureWindowIT`, `ErasureWindowControllerTest`,
  `scripts/test/restore-drill.test.mjs` and `scripts/test/restoreDrillScript.test.mjs`.

## Latest local drill evidence (issue 748, 2027-01-02)

Fresh local drills were run on commit `4fd142486ebc` against a `pg_dump -Fc` copy of the running
Compose `full` profile database (`backups/awap-local-20270102.dump`, 367450 bytes, 96 live rows).
This is local drill evidence only, not a production DR proof.

| Drill | Result | Measured | Threshold | Evidence |
|---|---|---:|---:|---|
| Restore RTO + Flyway validation | PASS | RTO 27s | 14400s | [`restore-rto-20270102T171704Z-4fd142486ebc-runlocal-drill-20270102.json`](release/evidence/restore-rto-20270102T171704Z-4fd142486ebc-runlocal-drill-20270102.json) / [`.md`](release/evidence/restore-rto-20270102T171704Z-4fd142486ebc-runlocal-drill-20270102.md) |
| PITR RPO | PASS | RPO 1.836s (last restored canary 2027-01-02T17:15:06.164Z) | 900s | [`pitr-rpo-20270102T171512Z-4fd142486ebc-runlocal-drill-20270102.json`](release/evidence/pitr-rpo-20270102T171512Z-4fd142486ebc-runlocal-drill-20270102.json) / [`.md`](release/evidence/pitr-rpo-20270102T171512Z-4fd142486ebc-runlocal-drill-20270102.md) |

The PITR drill restored 2 before-target canary rows and 0 after-target rows across 5 archived WAL
segments. The erasure-window audit was exercised against a synthetic 2027-01-01 backup with a
2027-01-02 erasure watermark: it exited 1 with `RESTORE_BEFORE_ERASURE` and emitted
`awap_restore_window_violations_total 1`; with an older watermark it exited 0 with zero
violations. Negative tests for corrupt backup, missing metadata sidecar, clock-invalid timestamps,
override without follow-up and failed audit writes live in `scripts/test/restore-drill.test.mjs`
and `scripts/test/restoreDrillScript.test.mjs`.

Two defects surfaced during this re-run were fixed:

- `scripts/restore-drill.sh` now passes a non-production placeholder `JWT_SECRET` to the Flyway
  validation container so application startup does not fail before Flyway validation.
- The backend `validate` profile now includes `ValidationExitConfiguration`, which closes the
  application context after a successful startup; without it the scheduler threads kept the
  validation JVM alive and the restore drill appeared to hang after Flyway passed.

## Scheduled mandatory restore drill and quarterly cadence (issue 639)

`.github/workflows/restore-drill.yml` is a mandatory gate: no step uses `continue-on-error`, so a
missing secret, missing backup, corrupt dump, failed readiness/Flyway validation or RTO above 14400
seconds fails the job.

Required repository configuration:

- Secrets `DR_BACKUP_ACCESS_KEY`, `DR_BACKUP_SECRET_KEY` and `DRILL_BACKUP_ENCRYPTION_KEY`: a
  scoped drill-only object-store credential plus the backup encryption passphrase. They are
  validated in a dedicated preflight step before any fetch; when any is absent the job fails with
  an explicit missing-credentials error.
- Optional repository variable `DRILL_BACKUP_ENDPOINT` (default `http://minio:9000`).
- The fetch step runs `scripts/fetch-drill-backup.sh --destination backups`, which only accepts
  the dedicated `awap-drill-backups/drills` prefix (or a path below it), rejects `..`, absolute
  or doubled-slash paths and fails clearly when no backup is found. Production backups
  (`awap-postgres-backups`) are never fetched into CI; the drill bucket must contain synthetic or
  sanitized data only.
- The workflow builds the backend image for Flyway validation, runs `scripts/restore-drill.sh`
  with `EVIDENCE_DIR=docs/release/evidence`, `COMMIT` and `RUN_ID`, and uploads
  `docs/release/evidence/restore-rto-*.{json,md}` with `if: always()` and 365-day retention so
  evidence is produced for failing runs too.

Quarterly cadence: the workflow also runs a quarterly schedule (`0 4 1 1,4,7,10 *`). The
`quarterly-reminder` job runs `scripts/check-restore-drill-quarter.sh`, which looks for committed
`restore-rto-*.json` evidence whose `generatedAtUtc` falls in the current quarter. When present it
exits successfully without touching GitHub. When missing it searches open issues titled
`Quarterly restore drill <YYYY-QN> is missing`; it comments on an existing tracking issue instead of
opening a duplicate, and opens one only when none exists.

Manual reproduction (using a local dump and the local drill credentials):

```sh
export DR_BACKUP_ACCESS_KEY=... DR_BACKUP_SECRET_KEY=... DRILL_BACKUP_ENCRYPTION_KEY=...
scripts/fetch-drill-backup.sh --destination backups
RESTORE_PG_IMAGE=postgres:16-alpine \
BACKEND_IMAGE=ghcr.io/awap-platform/awap-backend:latest \
EVIDENCE_DIR=docs/release/evidence COMMIT="$(git rev-parse --short=12 HEAD)" RUN_ID=local \
BACKUP_ENCRYPTION_KEY="$DRILL_BACKUP_ENCRYPTION_KEY" REQUIRE_ENCRYPTED_BACKUP=1 \
scripts/restore-drill.sh --backup-file backups/<dump> --db-url jdbc:postgresql://localhost:5432/awap
```

Tests: `scripts/test/restoreWorkflow.test.mjs` (workflow structure, credential/fetch failure paths,
bucket-prefix boundary and quarterly reminder dedupe).
- **Backup encryption:** dumps are compressed, encrypted client-side with GPG AES-256 using the key
  injected from the secret store (`awap-backups-secret-key`, Vault path `awap-<env>/backups` property
  `encryption-key`), written as `awap-<timestamp>.dump.gz.gpg` plus a SHA-256 checksum, and the
  plaintext artifact is removed before the upload container runs. MinIO server-side encryption
  (SSE-S3) is enabled on `awap-postgres-backups` before upload and on the WAL archive path, which is
  a prefix of the same bucket. Encryption keys are rotated per [secret-rotation.md](secret-rotation.md).
- **Restore drill:** `scripts/restore-drill.sh` decrypts `.dump.gz.gpg` artifacts with the key from
  the environment before validating the custom-format dump (`pg_restore --list`), restores into a
  throwaway PostgreSQL container, runs Flyway validation and reports the measured RTO. A missing or
  corrupt dump, a missing key or a wrong key fails the drill cleanly (alert-ready exit code), and
  `--require-encrypted` refuses a plaintext dump on the encrypted restore path.

## MinIO: bucket versioning + cross-region replication

- Provisioning: the `provision-bucket` init container in
  `infra/k8s/base/pg-backup-cronjob.yaml` creates `awap-postgres-backups` with `mc mb --with-lock`
  (object lock can only be enabled at creation), verifies the bucket reports `GOVERNANCE` object
  lock and enabled versioning, applies the 90 day default retention with
  `mc retention set --default governance 90d` and verifies it with `mc retention info`. A missing or
  suspended lock/versioning setting, or a failed retention command, fails the backup job visibly
  instead of being swallowed; a second run on an existing bucket re-verifies the settings without
  recreating it. The upload container also applies SSE-S3 before copying artifacts.
- Versioning is enabled on `awap-documents`, `awap-files` and `awap-postgres-backups`; deleted or
  overwritten objects remain recoverable as versions until lifecycle expiry. The WAL archive prefix
  `awap-postgres-backups/wal/` is inside the same bucket, so it inherits the bucket versioning and
  SSE-S3 encryption; the dev `wal-shipper` verifies `mc version info` reports enabled before it
  copies a segment.
- `infra/k8s/base/minio-replication-cronjob.yaml` mirrors the buckets to the DR region endpoint
  (`awap-dr-secrets`) every 5 minutes (`*/5 * * * *`), with `concurrencyPolicy: Forbid`,
  `startingDeadlineSeconds: 60` and `activeDeadlineSeconds: 240`. Worst-case replication lag is
  `interval + starting deadline + active deadline = 300 + 60 + 240 = 600` seconds, leaving 300
  seconds of margin below the 900 second (15 minute) RPO target; `infra/test/replicationCadence.test.mjs`
  rejects a widened schedule, a non-Forbid policy, a malformed expression or a timeout at or above
  the interval. The drill records the measured lag with `REPLICATION_OBSERVED_LAG_SECONDS` in
  `replicationObservedLagSeconds` and fails when it exceeds 900 seconds. Each run writes a JSON status file (last success, duration,
  object and byte counts, failure flag) and a `metrics-reporter` sidecar pushes the
  `awap_replication_*` gauges to `prometheus-pushgateway`; the backup CronJob pushes
  `awap_backup_*` gauges the same way. The restore drill publishes
  `awap_restore_drill_last_success_timestamp_seconds`, `awap_restore_drill_last_run_failed`,
  `awap_restore_drill_last_run_duration_seconds` and `awap_restore_drill_measured_rpo_seconds`
  through the same reporter in `restore` mode; set `RESTORE_DRILL_STATUS_FILE` and
  `RESTORE_DRILL_MEASURED_RPO_SECONDS` when running `scripts/restore-drill.sh`. A status without a
  measured RPO field is rejected by the reporter and fails the drill instead of passing silently.
  The `awap-backup-replication` Prometheus rules alert on backup failure
  (`AwapBackupJobFailed`), a missing backup older than 26 hours (`AwapBackupMissing`), absent
  backup success series (`AwapBackupMetricsMissing` dead-man rule), restore drill failure
  (`AwapRestoreDrillFailed`), measured restore RPO above 900 seconds (`AwapRestoreRpoBreach`),
  replication failure (`AwapReplicationJobFailed`), replication lag above 900 seconds
  (`AwapReplicationLagHigh`) and absent replication success metrics
  (`AwapReplicationSuccessMissing`).

  First response for every backup and restore alert:

  | Alert | First response |
  |---|---|
  | `AwapBackupJobFailed` | Inspect the failed `awap-pg-backup` job pod logs, fix encryption/bucket/upload failure, then replay the backup job and confirm a fresh success timestamp. |
  | `AwapBackupMissing` | Confirm the CronJob schedule and bucket lock/versioning, replay the backup job, and verify `awap_backup_last_success_timestamp_seconds` is within 26 hours. |
  | `AwapBackupMetricsMissing` | Treat the vanished success series as a dead-man page: check the Pushgateway target, the metrics reporter sidecar and the reporter ConfigMap, then replay the backup job. |
  | `AwapRestoreDrillFailed` | Read the latest `restore-rto-*` evidence and the Restore Drill job log, fix the failed stage (credentials, backup fetch, restore, readiness or Flyway), and rerun the workflow. |
  | `AwapRestoreRpoBreach` | Compare `awap_restore_drill_measured_rpo_seconds` with the 900 second target, inspect WAL archive freshness and the PITR drill evidence, then replay WAL or rerun the PITR drill. |

  Alerts carry `service: backup` or `service: replication` and are grouped and deduplicated by
  `service` and `alertname` in `infra/prometheus/alertmanager.yml`. Full runbook steps are in
  [`operations-runbook.md`](operations-runbook.md#o41-backup-and-replication-alerts). The mirror is
  idempotent and re-run after any target outage.

## Failover procedure

The runnable procedure is `scripts/dr-failover.sh`. It reuses the DR overlay at
`infra/k8s/overlays/dr` (namespace `awap-dr`, host `dr.awap.example.com`, Vault role `awap-dr` and
`awap-dr/*` secret paths) and records an RTO checkpoint at every step:

| Step | Command and action | RTO checkpoint |
|---|---|---|
| 1. Fence | Confirm the failed region write path is stopped, then run `scripts/dr-failover.sh --fence-confirmed`; the script scales `awap-backend` and `awap-ai-layer` to zero in `awap-prod`. Without explicit fence confirmation it refuses to continue. | RTO <= 5 minutes |
| 2. Verify DR secrets | The script runs `kubectl -n awap-dr get secret awap-dr-secrets awap-backups-secret-key` and stops with a missing-secret error before touching data. | RTO <= 15 minutes |
| 3. Restore or promote | The script runs `scripts/restore-drill.sh --db-url <DR_DB_URL>`, which restores the encrypted backup and runs Flyway validation; a validation failure stops the run and reports `step database-restore failed`. | RTO <= 120 minutes |
| 4. Start services | The script runs `kubectl apply -k infra/k8s/overlays/dr` to start the DR endpoints against the restored database. | RTO <= 130 minutes |
| 5. Validate readiness | The script polls `https://dr.awap.example.com/actuator/health/readiness`; it stops before any DNS or ingress change when readiness does not pass. | RTO <= 150 minutes |
| 6. Switch DNS and ingress | Point `awap.example.com` at `dr.awap.example.com` (or set `DNS_SWITCH_CMD`), then annotate the DR ingress with `awap.io/failover-active`; the concrete commands are printed by `--dry-run`. | RTO <= 165 minutes |
| 7. Record | Capture the timeline, measured RTO and RPO (including `replicationObservedLagSeconds`) in the quarterly drill evidence. | RTO <= 240 minutes |

Dry-run: `scripts/dr-failover.sh --dry-run --fence-confirmed` prints every step and its RTO
checkpoint without executing cluster or database commands. Tests:
`infra/test/drOverlay.test.mjs` and `infra/test/failoverScript.test.mjs`.

Prevent split-brain by keeping the failed region's write path fenced until it is rebuilt and
re-synchronised from the DR region. Roll back a false alarm by confirming the DR cluster is drained
and restoring the previous DNS target and the failed region replicas after the split-brain check.

## DR integration test suite (issue 646)

The executable DR matrix lives in `infra/dr/test` and runs in the scheduled
`.github/workflows/dr-tests.yml` workflow (weekly Tuesday 05:00 UTC and `workflow_dispatch`) with
`DR_INTEGRATION_TESTS=1`; the same files skip the container cases in pull request runs and keep the
fast pure checks:

| Scenario | Test | Prerequisites | Evidence |
|---|---|---|---|
| PITR restore to a timestamp | `PitrRestoreIT` in `infra/dr/test/pitr-restore.test.mjs` | Docker and `postgres:16-alpine` | `pitr-rpo-*.{json,md}` from `scripts/pitr-drill.sh` |
| Cross-region object replication | `MinioReplicationIT` in `infra/dr/test/minio-replication.test.mjs` | Docker and `bitnamilegacy/minio:latest` (server plus `mc`) | `dr-minio-replication-*.json` |
| Encrypted backup restore | `EncryptedRestoreIT` in `infra/dr/test/encrypted-restore.test.mjs` | Docker, `postgres:16-alpine` and host `gpg` | `dr-encrypted-restore-*.json` |
| Region failure and failover | `FailoverSimulationIT` in `infra/dr/test/failover-simulation.test.mjs` | Node HTTP server (no external network) | `dr-failover-simulation-*.json` |
| Restore inconsistency detection | `RestoreConsistencyTest` in `infra/dr/test/restore-consistency.test.mjs` and `scripts/test/restoreConsistency.test.mjs` | Docker and `postgres:16-alpine` for the database case | CLI output plus consistency manifest fixtures |

The scheduled workflow uploads `docs/release/evidence/dr-*.json`, `pitr-rpo-*.json` and
`pitr-rpo-*.md` as an artifact for 90 days with `if: always()`, so failing runs keep their evidence.
`scripts/restore-drill.sh` accepts `RESTORE_CONSISTENCY_MANIFEST`; when set, the restored schema
version, table row counts and md5 row checksums are compared with
`scripts/restore-consistency.mjs` before Flyway validation, and a missing table, checksum mismatch
or schema drift stops the drill with an alert. Fast helper tests run in pull request CI through
`scripts/test/restoreConsistency.test.mjs` and `infra/test/drSuiteContract.test.mjs`; the restore
drill and backup manifest script suite runs in the `Kubernetes Overlays` job of `.github/workflows/ci.yml`
(`scripts/test/restore-drill.test.mjs`, `restoreDrillScript.test.mjs`, `restoreDrillEncryption.test.mjs`,
`restoreWorkflow.test.mjs`, `backupEncryption.test.mjs`, `restoreConsistency.test.mjs`,
`check-compliance.test.mjs`, `pitr-drill.test.mjs` and `infra/test/pg-backup.test.mjs`).

## Validation and tests

- `scripts/restore-drill.sh` (run by `.github/workflows/restore-drill.yml`): backup integrity,
  restore, Flyway validation, RTO log line, clean failure on missing/corrupt backups.
- `scripts/check-compliance.sh`: verifies every file referenced by the compliance inventory exists.
- Quarterly drill: run the restore against a fresh environment, record RTO/RPO numbers and file
  the evidence; any miss against the targets opens a remediation item in the ISMS risk register.
