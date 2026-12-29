# Data processing inventory and retention policy (KVKK / GDPR)

This inventory records the personal-data categories processed by AWAP, their purpose, legal basis,
storage location and retention/erasure behaviour.

## Roles

- **Data controller:** the customer tenant that determines the purposes and means of processing.
- **Data processor:** AWAP platform operator, acting on documented instructions under the DPA
  ([dpa-template.md](dpa-template.md)).

## Processing inventory

| Data category | Examples | Purpose | Legal basis (GDPR / KVKK) | Storage | Retention | Erasure / anonymisation | Evidence |
|---|---|---|---|---|---|---|---|
| Identity data | e-mail, full name, role, password hash | Authentication, authorisation, audit | Art. 6(1)(b) / KVKK 5(2)(c) | `users`, `sso_identities` | Account lifetime | Soft delete, then the verified erasure flow hard deletes the user row and the SSO identities and writes an evidence row | `backend/identity/src/main/java/com/awap/identity/domain/User.java`, `backend/identity/src/main/java/com/awap/identity/domain/SsoIdentity.java`, `backend/identity/src/main/java/com/awap/privacy/application/ErasureService.java` |
| Authentication telemetry | failed-login counts, lockout expiry, refresh-token hashes | Account security | Art. 6(1)(f) / KVKK 5(2)(f) | `users`, `refresh_tokens` | Token TTL (7 d) + rotation family revocation | Token rows revoked/purged; no raw tokens stored | `backend/identity/src/main/java/com/awap/identity/domain/RefreshToken.java`, `backend/identity/src/test/java/com/awap/identity/application/RefreshTokenRotationServiceTest.java` |
| Audit trail | actor id, action, entity, timestamps | Accountability, security investigations | Art. 6(1)(c)/(f) | `organization_audit_events` | 400 days platform rows; tenant policy | Immutable; personal fields minimised and masked | `backend/identity/src/main/java/com/awap/organization/domain/OrganizationAuditEvent.java`, `backend/identity/src/main/java/com/awap/organization/application/AuditRetentionScheduler.java`, `awap.audit.platform-retention-days` |
| Workflow data | form submissions, task comments, attachments | Contract execution of customer processes | Art. 6(1)(b) | `form_submissions`, `tasks`, `task_comments`, `task_attachments`, object storage | Per-tenant policy: 365 days default for instances, submissions, tasks, comments and attachments, configurable 1 to 3650 days | Archived to tenant-scoped JSONL then physically deleted in bounded batches; active workflows, open tasks, held rows and deleting tenants are skipped | `backend/identity/src/main/java/com/awap/retention/application/WorkflowDataRetentionScheduler.java`, `awap.retention.workflow-data.batch-size`, `backend/identity/src/test/java/com/awap/retention/infrastructure/WorkflowDataRetentionIT.java` |
| Notifications | recipient address/token, delivery status, rendered body | Service messaging | Art. 6(1)(b) | `notification_deliveries` | 30 d read / 180 d unread (`NOTIFICATION_READ_RETENTION_DAYS`, `NOTIFICATION_UNREAD_RETENTION_DAYS`) | Purge schedulers; suppression list append-only | `backend/identity/src/main/java/com/awap/notification/application/NotificationDeliveryPurgeScheduler.java`, `awap.notification.read-retention-days`, `awap.notification.unread-retention-days` |
| Execution logs | node outcomes, correlation ids | Debugging, replay | Art. 6(1)(b)/(f) | `execution_logs` | 7 days (`EXECUTION_LOG_RETENTION_DAYS`), archived to tenant-scoped JSONL before deletion | Purged in bounded batches per active tenant; legal-hold rows skipped; tenant deletion cascades | `backend/identity/src/main/java/com/awap/engine/application/ExecutionLogRetentionScheduler.java`, `awap.execution-log.retention.days`, `backend/identity/src/test/java/com/awap/engine/infrastructure/ExecutionLogRetentionIT.java` |
| Copilot sessions | prompt/answer turns, optional redacted context | AI assistance | Art. 6(1)(b) | `copilot_sessions`, `copilot_turns` | Configured retention job (`CopilotRetentionJob`) | Redacted content removed by retention job | `backend/identity/src/main/java/com/awap/ai/application/CopilotRetentionJob.java`, `backend/identity/src/main/java/com/awap/ai/domain/CopilotSession.java` |
| Backups | PostgreSQL dumps/WAL, object versions | Disaster recovery | Art. 6(1)(f) / Art. 32 | MinIO `awap-postgres-backups` | 90 days | Encrypted; restore and PITR targets before the latest completed erasure are refused by `restore-window-check.mjs` and `RestoreWindowCheck`, unless an audited override with a mandatory re-erasure follow-up is recorded | `infra/k8s/base/pg-backup-cronjob.yaml`, `scripts/restore-window-check.mjs`, `backend/identity/src/main/java/com/awap/dr/application/RestoreWindowCheck.java` |

The Evidence column names the code path, configuration key or tracking issue behind each row; it is
validated by `scripts/check-kvkk-audit.mjs`, together with the audit record in
[compliance/kvkk-gdpr-audit.md](compliance/kvkk-gdpr-audit.md). Rows without a working
implementation cite the open gap issue instead.

## Right to be forgotten (KVKK Art. 7 / GDPR Art. 17)

The request workflow (intake, identity verification, execution, response timeline and owners) is
documented in the audit record at [compliance/kvkk-gdpr-audit.md](compliance/kvkk-gdpr-audit.md).
The verified erasure flow (issue #651) is implemented in
`backend/identity/src/main/java/com/awap/privacy/` and exposed under
`/api/v1/admin/data-subject-requests`. The tenant-level hard delete (issue #652) is implemented in
`backend/identity/src/main/java/com/awap/tenancy/` and exposed under
`/api/v1/platform/tenant-deletions`: a confirmed request (one-time token, cooling-off window)
flips the tenant to `PENDING_DELETION` so login is refused, then the resumable purge worker
revokes the sessions, deletes every tenant table in dependency order through the guarded definer
function, deletes every object version in the tenant buckets and keeps the anonymised tenant row
plus one immutable evidence row.

1. A verified erasure request is scoped to the tenant and the data subject.
2. Row-level tenant policies (`tenant_id` + RLS) scope every delete; the application erasure path
   removes or anonymises the subject's rows and dependent records.
3. Soft-deleted rows are physically removed by the retention scheduler; audit rows are retained
   only where a legal obligation exists and contain minimised/masked fields.
4. Backups are encrypted and expire on the 90-day schedule; restore and PITR targets before the
   latest completed erasure are refused by `scripts/restore-window-check.mjs` and the backend
   `RestoreWindowCheck`, unless an audited override records a mandatory re-erasure follow-up.

## Retention and deletion operations

| Scheduler | Scope | Configuration |
|---|---|---|
| `NotificationDeliveryPurgeScheduler` | notification deliveries by read/unread window | `awap.notification.read-retention-days`, `unread-retention-days` |
| `OutboxPurgeScheduler` | outbox events after archive | `awap.outbox.retention-days`, `OUTBOX_ARCHIVE_PATH` |
| `ExecutionLogRetentionScheduler` | execution logs per active tenant, in bounded batches after archive; legal-hold rows skipped | `awap.execution-log.retention.days` (7; tenant override `EXECUTION_LOG`), `batch-size` (500), `archive-enabled`, `archive-path`, `enabled`, `cron` |
| `WorkflowDataRetentionScheduler` | workflow instances, form submissions, tasks, task comments and attachments per active tenant, in bounded batches after archive; active work and held rows skipped | `awap.retention.workflow-data.batch-size` (500), `archive-enabled`, `archive-path`, `enabled`, `cron`; per-tenant overrides in `tenant_retention_policies` |
| `AuditRetentionScheduler` | platform audit rows | `awap.audit.platform-retention-days` (400) |
| `CopilotRetentionJob` | copilot session turns | AI retention configuration |
| `SsoStateService.purgeExpired` | expired SSO authorization state | hourly schedule |
| `SamlSsoService.purgeExpiredReplays` | expired SAML replay-guard rows | hourly schedule |
| `TenantPurgeWorker` | confirmed tenant deletions: sessions, every tenant table, object versions, anonymised tenant row | `awap.privacy.tenant-deletion.cooling-off-hours` (24), `worker-interval-ms` (60000), `worker-enabled` (true) |

## Workflow data retention policy

Issue #654 implements the per-class tenant policy and the archive-then-delete scheduler:

| Data class | Default window | Eligible when |
|---|---|---|
| `WORKFLOW_INSTANCE` | 365 days | terminal state (`COMPLETED`, `FAILED`, `CANCELLED`), updated before the cutoff, no open task references it |
| `EXECUTION_LOG` | 7 days | created before the cutoff, not held; purged by `ExecutionLogRetentionScheduler` with the tenant override |
| `FORM_SUBMISSION` | 365 days | soft-deleted, created before the cutoff, not linked to an active workflow |
| `TASK` | 365 days | closed (`REJECTED`, `APPROVED`, `COMPLETED`, `CANCELLED`), closed before the cutoff |
| `TASK_COMMENT` | 365 days | soft-deleted, updated before the cutoff, parent task is not open |
| `ATTACHMENT` | 365 days | soft-deleted, created before the cutoff, parent task is not open |

Bounds are 1 to 3650 days, enforced by the API, the Java policy and the table check constraint.
Tenant admins manage overrides through `/api/v1/admin/retention/policies` (GET), `PUT
/api/v1/admin/retention/policies/{dataClass}` (audited as `RETENTION_POLICY_UPDATED` with the old
and new window) and count the next pass through `GET /api/v1/admin/retention/dry-run`. The dry-run
and the purge share the same eligibility predicate. Rows with `retention_hold` are skipped until the
hold is removed, and tenants pending deletion are left to the tenant purge worker.

## Cross-border transfer

Data remains in the configured region (see [capacity-planning.md](capacity-planning.md)); the DR
replica region is recorded in the customer DPA. Standard contractual clauses apply where required.
The configured sub-processors and the transfer mechanism per processor are listed and validated in
the audit record ([compliance/kvkk-gdpr-audit.md](compliance/kvkk-gdpr-audit.md)).

## Verification

```sh
node scripts/check-kvkk-audit.mjs
node --test scripts/test/kvkkInventory.test.mjs
```

The gate fails when an inventory row has no legal basis or retention entry, when an evidence path or
configuration key does not resolve, when a configured external provider is missing from the
sub-processor list, when a gap has no tracking issue, or when the audit review left its documented
cycle.
