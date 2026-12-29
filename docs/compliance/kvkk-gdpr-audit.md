---
type: kvkk-gdpr-compliance-audit
id: KVKK-GDPR-2026
reviewed_at: 2026-12-20
owner: dpo
review_cycle_days: 365
status: current
sub_processors:
  - id: email
    provider: SMTP relay configured per deployment (NOTIFICATION_SMTP_HOST)
    purpose: transactional notification e-mail
    transfer: SMTP with STARTTLS to the relay the operator configures
  - id: sms
    provider: SMS gateway configured per deployment (NOTIFICATION_SMS_ENDPOINT)
    purpose: SMS notification delivery
    transfer: HTTPS to the gateway the operator configures
  - id: push
    provider: push gateway configured per deployment (NOTIFICATION_PUSH_ENDPOINT)
    purpose: mobile push notification delivery
    transfer: HTTPS to the gateway the operator configures
  - id: slack
    provider: Slack incoming webhook
    purpose: chat notifications to a tenant channel
    transfer: HTTPS webhook to an allowlisted Slack host
  - id: teams
    provider: Microsoft Teams workflow webhook
    purpose: chat notifications to a tenant channel
    transfer: HTTPS webhook to an allowlisted Teams host
  - id: openai
    provider: OpenAI-compatible LLM endpoint (AI_OPENAI_BASE_URL)
    purpose: AI copilot completion and extraction when the operator enables it
    transfer: HTTPS to the operator-configured endpoint; prompts pass the guardrail redaction first
  - id: embedding
    provider: OpenAI-compatible embedding endpoint (KNOWLEDGE_EMBEDDING_ENDPOINT)
    purpose: knowledge retrieval embeddings for explicitly allowlisted tenants only
    transfer: HTTPS to the operator-configured endpoint
gaps: []
---

# KVKK/GDPR compliance audit record KVKK-GDPR-2026

Compliance audit of the personal-data processing recorded in
[data-processing-inventory.md](../data-processing-inventory.md) against KVKK and GDPR obligations.
The audit is refreshed once per documented review cycle (365 days); each gap below is tracked in an
open issue and closed in the pull request that delivers it. Roles are named, never people, and every
example is synthetic.

## Scope

- The processing inventory rows in `data-processing-inventory.md`: identity data, authentication
  telemetry, audit trail, workflow data, notifications, execution logs, copilot sessions and backups.
- The retention schedulers, purge configuration and Flyway migrations that implement them, plus the
  logging and audit masking rules in `CLAUDE.md` and `docs/audit-model.md`.
- The external providers the application can be configured to call, derived from
  `backend/identity/src/main/resources/application.yml`.

Out of scope: customer-controlled configuration of the external endpoints, customer IdP agreements
and the content the customer itself enters into form fields.

## Inventory verification

Each category was checked against the code path or configuration key recorded in the Evidence
column of the inventory:

- **Identity data**: `users` and `sso_identities` back the row (`User.java`, `SsoIdentity.java`); the soft-delete flag exists and the verified erasure flow (`ErasureService.java`) hard deletes the user row and the SSO identities with an evidence row.
- **Authentication telemetry**: refresh tokens are stored hashed with rotation family revocation (`RefreshToken.java`) and covered by `RefreshTokenRotationServiceTest`.
- **Audit trail**: append-only `organization_audit_events`, platform rows purged after 400 days by `AuditRetentionScheduler` with `awap.audit.platform-retention-days`; no TENANT-row purge job exists, which matches the tenant-policy claim.
- **Workflow data**: `form_submissions`, `tasks`, `task_comments` and `task_attachments` are archived then purged in bounded batches by `WorkflowDataRetentionScheduler` past the per-tenant per-class window (`tenant_retention_policies`, default 365 days); active workflows, open tasks, held rows and tenants pending deletion are excluded, and the dry-run and update endpoints live under `/api/v1/admin/retention`.
- **Notifications**: read retention 30 days and unread retention 180 days come from `awap.notification.read-retention-days` and `awap.notification.unread-retention-days`, enforced by `NotificationDeliveryPurgeScheduler`.
- **Execution logs**: `execution_logs` exists (`ExecutionLog.java`) and is archived then purged in bounded batches by `ExecutionLogRetentionScheduler` past the `awap.execution-log.retention.days` window (default 7 days); legal-hold rows are excluded and deleting tenants are left to the tenant purge worker.
- **Copilot sessions**: `copilot_sessions` and `copilot_turns` exist (`CopilotSession.java`); `CopilotRetentionJob` removes turns on a configuration-driven schedule and `CopilotSessionServiceTest` covers the purge.
- **Backups**: encrypted nightly dump and WAL archive in `infra/k8s/base/pg-backup-cronjob.yaml` with 90 day retention; restore and PITR targets before the latest completed erasure are refused by `scripts/restore-window-check.mjs`, and the backend exposes the minimum restore point from the append-only evidence tables with an audited override plus mandatory re-erasure follow-up.

## Legal basis

| Data category | Legal basis | Assessment |
|---|---|---|
| Identity data | Art. 6(1)(b) / KVKK 5(2)(c) | Basis matches the contractual need to authenticate and authorise the tenant's users. |
| Authentication telemetry | Art. 6(1)(f) / KVKK 5(2)(f) | Legitimate interest in account security; token hashes only, no raw tokens. |
| Audit trail | Art. 6(1)(c)/(f) | Legal obligation and legitimate interest; minimised fields, raw signup address never stored. |
| Workflow data | Art. 6(1)(b) | Processing on customer instruction under the DPA. |
| Notifications | Art. 6(1)(b) | Delivery of requested service messages; recipient data kept to the delivery record. |
| Execution logs | Art. 6(1)(b)/(f) | Debugging and replay under the customer instruction. |
| Copilot sessions | Art. 6(1)(b) | Optional AI assistance; prompts are redacted before any provider call. |
| Backups | Art. 6(1)(f) / Art. 32 | Integrity and availability; encrypted at rest, restored only through the drill. |

No category is processed without a recorded basis. The customer remains the controller and the
operator processes on documented instructions under [dpa-template.md](../dpa-template.md).

## Retention verification

| Control | Verified against | Result |
|---|---|---|
| Notification purge windows | `awap.notification.read-retention-days` (30), `awap.notification.unread-retention-days` (180), `NotificationDeliveryPurgeSchedulerTest` | Holds |
| Platform audit retention | `awap.audit.platform-retention-days` (400), `AuditRetentionSchedulerTest`, `AuditRetentionPolicyTest` | Holds for PLATFORM rows; TENANT rows follow the tenant policy |
| Outbox retention | `awap.outbox.retention-days` (7), `OutboxPurgeSchedulerTest` | Holds; archive before delete |
| Copilot session retention | `CopilotRetentionJob`, `CopilotSessionServiceTest` | Holds; expired turns are purged |
| Execution-log retention | `awap.execution-log.retention.days` (7), `ExecutionLogRetentionSchedulerTest`, `ExecutionLogRetentionIT` | Holds; archive before delete, legal-hold rows excluded, deleting tenants skipped |
| Workflow, form and task retention | `awap.retention.workflow-data.batch-size` (500), `tenant_retention_policies`, `WorkflowDataRetentionSchedulerTest`, `WorkflowDataRetentionIT` | Holds; archive before delete, active work and holds skipped, dry-run matches purge |
| Backup retention | `infra/k8s/base/pg-backup-cronjob.yaml` 90 days with object lock, `scripts/restore-window-check.mjs`, `ErasureWindowIT` | Holds; pre-erasure restore points refused unless audited override with a re-erasure follow-up |

## Access logs and masking

- Application logs pass through `PiiMasker` and the masking console appender; `PiiMaskerTest` and
  `PiiMaskingConsoleAppenderTest` assert that e-mail addresses, bearer tokens and password values
  are masked before they reach the log line.
- Analytics events pass `AnalyticsPiiRedactor` before they leave the service.
- The audit trail is append-only: `awap_app` has no UPDATE or DELETE policy on
  `organization_audit_events`, and the platform purge only runs through a `SECURITY DEFINER` helper
  (`docs/audit-model.md`, proved by `AuditScopePostgresIT` and `PlatformAuditReaderTest`).
- Row-level tenant policies scope every read and write; cross-tenant access is exercised by
  `TenantIsolationITest`.
- Access to the audit export is limited to the tenant admin role and a `SYSTEM_ADMIN` scoped to one
  tenant; export size is capped at 10 000 rows.
- Gap: log retention itself (how long container logs live) is a deployment setting and is not
  covered by this repository; the operators record it in the customer DPA.

## Deletion and anonymisation

- Implemented today: `AdminConsoleService.deleteUser` marks the user row deleted, revokes nothing
  else by itself, and emits `UserDeletedEvent`; `SsoIdentity` rows are removed by the SSO account
  service on unlink; notification deliveries and outbox events are purged by their schedulers.
- Implemented (issue #651): the `data_subject_requests` and erasure evidence tables, the
  `DataSubjectRequestService` verification step and the `ErasureService` execution with its
  resumable steps. A verified erasure hard deletes the subject's user row, refresh tokens, SSO
  identities and copilot turns, anonymises task comments, copilot sessions and notification
  deliveries, redacts the subject's audit rows through the `awap_redact_subject_audit` definer
  function, evicts the notification preference cache and deletes the subject's knowledge index
  documents. One immutable `erasure_evidence` row records the opaque subject reference and
  per-table counts. Endpoints live under `/api/v1/admin/data-subject-requests` with admin role
  checks, tenant scope, CSRF and a per actor rate limit.
- Implemented (issue #652): the `tenants.deletion_state` lifecycle (`ACTIVE`, `PENDING_DELETION`,
  `DELETED`), the platform-admin endpoints under `/api/v1/platform/tenant-deletions`, the
  `TenantDeletionService` confirmation step with a one-time confirmation-token digest and the
  cooling-off window (`awap.privacy.tenant-deletion.cooling-off-hours`, default 24 hours), the
  resumable `TenantPurgeWorker` and the `TenantPurgeScheduler` pass over confirmed requests
  (`awap.privacy.tenant-deletion.worker-interval-ms`, default 60 seconds). Every endpoint requires `USER_MANAGE` and the service requires `SYSTEM_ADMIN`. A tenant
  pending deletion is refused at login (`AWAP-IDN-0028`) from the request on. The purge revokes the
  tenant sessions, deletes every table with a tenant id in dependency order through the guarded
  definer function `awap_purge_tenant_table` (including the append-only incident timeline), deletes
  every object version under the tenant prefix in the promoted and quarantine buckets, and keeps
  the minimum anonymised tenant record. One immutable `tenant_deletion_evidence` row plus the
  per-step `tenant_purge_steps` rows record counts only, never tenant data.
- Anonymisation rule: a retained row keeps its aggregate identifiers and timestamps and replaces
  personal fields with a sentinel value; the row is never copied into the evidence record.

## Tenant deletion and retained record

A tenant deletion is a two-stage platform operation:

1. Request: a `SYSTEM_ADMIN` calls `POST /api/v1/platform/tenant-deletions/{tenantId}`. The tenant
   flips to `PENDING_DELETION` (its login is refused from this moment), a request row opens with a
   cooling-off window, and the one-time confirmation token is returned once; only its one-way
   digest is stored.
2. Confirm: `POST /api/v1/platform/tenant-deletions/{tenantId}/confirm` requires the matching token
   and an elapsed cooling-off window, then runs the purge inline (the same worker that the
   scheduler runs every minute for confirmed requests). `GET .../{tenantId}` reports the state,
   the latest request and the evidence.

The purge runs as recorded, resumable steps: revoke sessions, every tenant table in dependency
order, the object store, the anonymised tenant record. A failing step leaves the request `FAILED`
with the step name and the next run resumes from the next unfinished step without counting a row
twice. The retained minimum record is the tenant row itself: id, plan, timestamps and the anonymised
`deleted-<id>` slug and `Deleted tenant` name; the append-only `erasure_evidence` and
`tenant_deletion_evidence` rows are retained as legal evidence. Everything that has a `tenant_id`
column, except the tenant row and those two evidence tables and the deletion bookkeeping, is
deleted; the `erasure_evidence` table holds counts only. A completed request answers a repeated
confirmation with its existing evidence and touches nothing again. Backups of the deleted tenant
expire on the 90 day schedule; a restore target before the recorded deletion is refused by the
erasure window check unless an audited override records the mandatory re-erasure follow-up. Proof lives in
`TenantPurgeIT` (PostgreSQL), `TenantPurgeRepositoryTest` (repository SQL),
`MinioTenantObjectStoreTest` and `TenantObjectCleanupIT` (object versions), and
`TenantDeletionServiceTest`, `TenantPurgeWorkerTest`, `TenantPurgeSchedulerTest`,
`TenantDeletionControllerTest` and `TenantDeletionLoginTest`.

## Sub-processors

Every provider the application can be configured to call is listed in the `sub_processors` block of
this record and validated against `application.yml`:

| Provider id | Provider | Purpose | Transfer mechanism |
|---|---|---|---|
| email | SMTP relay configured per deployment | Notification e-mail | SMTP with STARTTLS |
| sms | SMS gateway configured per deployment | SMS notifications | HTTPS |
| push | Push gateway configured per deployment | Mobile push notifications | HTTPS |
| slack | Slack incoming webhook | Chat notifications | HTTPS webhook to an allowlisted host |
| teams | Microsoft Teams workflow webhook | Chat notifications | HTTPS webhook to an allowlisted host |
| openai | OpenAI-compatible LLM endpoint | Copilot completion and extraction (opt-in) | HTTPS, guarded prompts |
| embedding | OpenAI-compatible embedding endpoint | Knowledge embeddings for allowlisted tenants | HTTPS |

The customer DPA names the sub-processor the operator configures for each deployment; no provider
is enabled by default.

## Transfers

Data stays in the configured region (see [capacity-planning.md](../capacity-planning.md)); the DR
replica region is recorded in the customer DPA. Transfers to a sub-processor outside the region rely
on the standard contractual clauses named in the DPA, and the mechanism per provider is the one in
the Sub-processors table. No transfer to a provider that is not listed is possible: a provider needs
its configuration block and endpoint, both of which the gate compares against this record.

## Open gaps

No open gaps. The former coverage gap G6 closed with the compliance test matrix in
[compliance/README.md](README.md#compliance-test-matrix) and the compliance integration suites
`ErasureComplianceIT`, `RetentionComplianceIT`, `ComplianceAuthorizationIT` and `PurgeResumeIT`.

The audit keeps `status: current` while no gap is open; opening a gap flips it back to `open-gaps`
in the same pull request.

## Data subject request workflow

| Stage | Owner | Timeline | Output |
|---|---|---|---|
| Intake | tenant admin for tenant data, DPO for cross-tenant requests | day 0 | request accepted with tenant, subject identifier, type (erasure or access) and status; recorded as a data subject request row |
| Verification | tenant admin, or DPO when the requester is not a tenant user | within 3 business days | `verified_by` actor and verification time recorded; an unverified request is never executed and a self-verified request is refused |
| Execution | platform-security | within 15 days of verification | erasure or anonymisation, or an access export, executed by the erasure or export service; one immutable evidence row with counts and timestamps |
| Response | DPO | within 30 days of receipt, extendable once by 30 days with notice | requester and controller notified with the outcome and the legal retention exceptions applied |

Exceptions (legal retention, audit obligations) are recorded per stage: audit rows keep their
action, entity and timestamp and lose the actor and free-form values through
`awap_redact_subject_audit`; task comments and copilot sessions keep their aggregate ids and are
written by the sentinel `ANONYMISED_ACTOR`; notification deliveries keep the row with an opaque
`erased:<requestId>` recipient; billing records keep the anonymised tenant reference; and backups
expire on the 90 day schedule without being restored into a serving cluster: the restore window
check refuses any target before the latest completed erasure unless an audited override records a
mandatory re-erasure follow-up. The workflow is implemented as of issue #651: a request is opened, verified
by an actor other than the subject, executed with a per-step progress record that resumes after a
failure without double counting, and answered with one immutable evidence row. A completed request
answers a repeated execution with its existing evidence and touches no table again.

## Review

- Auditor: DPO, with the Platform Security evidence review recorded in
  [audit/records/IA-2026-Q4.md](../audit/records/IA-2026-Q4.md).
- Reviewed: 2026-12-20 against the committed repository state.
- Next review: within 365 days (by 2027-12-20); the gate fails when the review date leaves the
  documented cycle.
- Re-run the validation with `node scripts/check-kvkk-audit.mjs` and
  `node --test scripts/test/kvkkInventory.test.mjs`.
