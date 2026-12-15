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
- **Continuous WAL archiving (PITR):** PostgreSQL must run with `archive_mode=on` and
  `archive_command` shipping WAL segments to `awap-postgres-backups/wal/` (managed PostgreSQL uses
  the equivalent continuous backup / point-in-time recovery feature). This bounds RPO to the WAL
  archive interval (target ≤ 15 minutes).
- **Backup encryption:** dumps are encrypted with the data-encryption key injected from the secret
  store (`awap-backups-secret-key`); MinIO server-side encryption is enabled for the backup bucket
  and the WAL prefix. Encryption keys are rotated per [secret-rotation.md](secret-rotation.md).
- **Restore drill:** `scripts/restore-drill.sh` verifies the archive (`gzip -t`), restores into a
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
