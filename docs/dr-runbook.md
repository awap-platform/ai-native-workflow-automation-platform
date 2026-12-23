# Backup, disaster recovery and failover runbook

## Objectives

| Metric | Target | Verification |
|---|---|---|
| RPO (PostgreSQL) | ≤ 15 minutes | Continuous WAL archiving to object storage; `scripts/restore-drill.sh` reports the restore point |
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
  the recorded settings below. The 300 second archive timeout bounds the worst-case WAL switch
  interval and RPO below the 15 minute target.

## PITR configuration matrix

| Environment | Mechanism | Settings recorded in repository | RPO bound |
|---|---|---|---|
| dev | in-cluster StatefulSet WAL archive to MinIO | `infra/k8s/platform/dev/postgres.yaml`: `archive_mode=on`, `wal_level=logical`, `archive_timeout=300`, `archive_command` to `/wal-archive`, `wal-shipper` to `awap-postgres-backups/wal/` with versioning and SSE-S3 | 300 s archive timeout, ≤ 15 min target |
| staging | managed PostgreSQL continuous backup/PITR | provider backup config recorded here: `archive_mode=on`, `archive_timeout=300`, continuous backup/PITR enabled, WAL retention ≥ 7 days, SSE encrypted storage | ≤ 15 min |
| prod | managed PostgreSQL continuous backup/PITR | provider backup config recorded here: `archive_mode=on`, `archive_timeout=300`, continuous backup/PITR enabled, WAL retention ≥ 14 days, cross-region encrypted storage | ≤ 15 min |

Verification: `scripts/dr-verify.sh` asserts `archive_mode=on`, `archive_timeout` ≤ 900 and WAL
archive lag within `WAL_ARCHIVE_LAG_MAX_SECONDS` (default 900). The upload/read-back path is
exercised by `scripts/wal-archive-job.sh <wal-file>` against the durable prefix.
- **Backup encryption:** dumps are encrypted with the data-encryption key injected from the secret
  store (`awap-backups-secret-key`); MinIO server-side encryption is enabled for the backup bucket
  and the WAL prefix. Encryption keys are rotated per [secret-rotation.md](secret-rotation.md).
- **Restore drill:** `scripts/restore-drill.sh` validates the custom-format dump (`pg_restore --list`), restores into a
  throwaway PostgreSQL container, runs Flyway validation and reports the measured RTO. A missing or
  corrupt dump fails the drill cleanly (alert-ready exit code).

## MinIO: bucket versioning + cross-region replication

- Versioning is enabled on `awap-documents`, `awap-files` and `awap-postgres-backups`; deleted or
  overwritten objects remain recoverable as versions until lifecycle expiry.
- `infra/k8s/base/minio-replication-cronjob.yaml` mirrors the buckets to the DR region endpoint
  (`awap-dr-secrets`) every 30 minutes. Replication lag is monitored; an RPO breach raises an
  alert. The mirror is idempotent and re-run after any target outage.

## Failover procedure

1. **Declare** a region failure (Sev1) and notify customers.
2. **Verify DR data** — confirm the target region's PostgreSQL PITR/backup and MinIO mirror are
   within the RPO target; record the last replicated timestamp.
3. **Restore services** — apply the `infra/k8s/overlays` DR overlay (or run
   `scripts/restore-drill.sh --db-url <dr-url>` for a validated restore) and point DNS/Ingress at the
   DR cluster.
4. **Validate** — `/actuator/health` readiness, Flyway validate, one login/task journey, and confirm
   the failover timestamp of every restored data store.
5. **Prevent split-brain** — keep the failed region's write path fenced until it is rebuilt and
   re-synchronised from the DR region.
6. **Record** — capture the timeline and measured RTO/RPO in the incident record and the quarterly
   drill evidence.

## Validation and tests

- `scripts/restore-drill.sh` (run by `.github/workflows/restore-drill.yml`): backup integrity,
  restore, Flyway validation, RTO log line, clean failure on missing/corrupt backups.
- `scripts/check-compliance.sh`: verifies every file referenced by the compliance inventory exists.
- Quarterly drill: run the restore against a fresh environment, record RTO/RPO numbers and file
  the evidence; any miss against the targets opens a remediation item in the ISMS risk register.
