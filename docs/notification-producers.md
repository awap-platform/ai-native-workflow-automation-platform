# Notification producers (issue #203)

Task and workflow lifecycle events now publish a durable `NOTIFICATION_REQUESTED` outbox record, so
the notification service is fed by production traffic instead of only by manual/API calls.

## Event → template matrix

| Event | Template key | Dedupe policy |
|---|---|---|
| `TASK_ASSIGNED` (create with assignee, assign, reassign, claim) | `task-assigned` | transactional |
| `TASK_APPROVED` | `task-approved` | transactional |
| `TASK_REJECTED` | `task-rejected` | transactional |
| `TASK_COMPLETED` | `task-completed` | transactional |
| `TASK_ESCALATED` | `task-escalated` | periodic (time-boxed) |
| `TASK_REMINDER` | `task-reminder` | durable per-(task, offset) marker |
| `SLA_WARNING` | `sla-warning` | durable per-deadline marker (`SLA_WARNING:<deadlineId>`) |
| `SLA_BREACH` | `sla-breach` | durable per-deadline marker (`SLA_BREACH:<deadlineId>`) |
| `SLA_MONTHLY_REPORT` | `sla-monthly-report` | transactional (`sla-monthly-report:<tenantId>:<month>`) |
| `WORKFLOW_STARTED` | `workflow-started` | transactional |
| `WORKFLOW_COMPLETED` | `workflow-completed` | transactional |
| `WORKFLOW_FAILED` | `workflow-failed` | transactional |
| `WORKFLOW_PAUSED` | `workflow-paused` | transactional |
| `WORKFLOW_RESUMED` | `workflow-resumed` | transactional |

An unmapped event uses the generic `notification` template and increments
`awap.notification.producer.template-fallback`, so a new event type is noisy rather than silent. The
matrix lives in `NotificationEventMatrix`; the built-in fallbacks are in
`NotificationTemplateRenderer`, and a tenant override of the same key/locale wins over both.

## How a request is produced

1. `TaskService` / `WorkflowEngineService` write the lifecycle fact through `OutboxEventPublisher`
   (`TASK`/`WORKFLOW` aggregate) **inside the caller's transaction** and fan it out in-process.
2. `NotificationEventProducer` (notification module) listens for `TaskLifecycleEvent` /
   `WorkflowLifecycleEvent` and resolves:
   - **recipient** — assignee, then the task creator (`created_by`, the task owner), then the tenant
     admin (`UserRepository.findFirstByTenantIdAndRole(…, TENANT_ADMIN)`);
   - **channel** — `awap.notification.default-channel` (default `EMAIL`; an unknown value falls back
     to `EMAIL` with a warning);
   - **locale** — `awap.notification.default-locale` (default `en`);
   - **template** — the matrix above.
3. The producer writes a `NOTIFICATION_REQUESTED` outbox row (same transaction) with
   `businessKey = <EVENT_TYPE>:<aggregateId>` and `eventType = <EVENT_TYPE>`. The relay maps that
   event type to the `notification.send` topic, and `NotificationRequestedEventListener` dispatches
   it; `NotificationService` hashes the business key into the dedupe key and creates exactly one
   delivery row per event type per aggregate (replays are suppressed inside the dedupe window and
   counted by `awap.notification.dedupe.suppressed`).
4. The delivery row **is** the inbox row (`notifications` reads `notification_deliveries`), so a
   produced notification is immediately visible to the tenant and invisible to every other tenant
   (RLS + tenant-scoped queries).

## Failure behaviour

The delivery transports themselves — SMTP, SMS gateway and push — plus their error classification,
provider ids and bounce suppression are documented in
[notification-providers.md](notification-providers.md).

- No recipient: logged, counted (`awap.notification.producer.missing-recipient`) and skipped. The
  task/workflow transaction still commits — a notification problem never fails the business action.
- Missing template override: the built-in English template renders; if the body cannot be rendered
  the delivery fails visibly (`TEMPLATE_RENDER_FAILED`) instead of being silently dropped.
- Duplicate Kafka record or repeated lifecycle event: the delivery row is the system of record and
  the repeat is suppressed, so the inbox keeps one row.

## Inbox and delivery visibility (phase 7)

The producer's delivery row is also the inbox row. The notification screen filters by read state,
channel, delivery status and recipient/template text, exposes retry attempts and the next retry time,
and lists suppressed recipients. Bulk read/unread is a client-side fan-out over idempotent PATCH
transitions, and partial failures are reported rather than rolled back. See
[`ui-ux/phase-7-documents-notifications.md`](ui-ux/phase-7-documents-notifications.md).

## Tests

- `NotificationEventMatrixTest` — every mapped event plus the fallback/normalisation.
- `NotificationEventProducerTest` — assignee → owner → admin fallback, missing recipient, generic
  template, configured channel/locale, invalid channel, serialization failure.
- `NotificationProducerPipelineTest` — producer payload → dispatch → one delivery row and one inbox
  row, tenant-scoped inbox, replay suppressed.
- `TaskLifecycleEventPublishingTest` / `WorkflowEngineServiceTest` — every task and workflow
  transition publishes the matching lifecycle fact.

## Adding a new event

1. Add the event type to `NotificationEventMatrix` and a built-in template to
   `NotificationTemplateRenderer`.
2. Publish the lifecycle fact from the owning service (outbox + in-process).
3. Extend `NotificationEventProducerTest` and the matrix test; the fallback counter makes a missed
   mapping visible in production.

## Customer SLA notifications (issue 628)

`SlaNotificationProducer` turns the `SLA_WARNING` trigger (emitted by the task reminder detector
and the process warning pass of `SlaBreachDetector`) and the `SLA_BREACH` trigger (emitted by
`SlaBreachDetector` per missed deadline) into customer notifications.

- **Recipients**: the tenant-scoped `sla_contact_policies` row (migration V76) holds configured
  recipient user ids and an optional channel preference. Empty or absent configuration falls back
  to the tenant's `TENANT_ADMIN` users; when none exist the tenant owner (`tenants.created_by`) is
  used and `awap.sla.notifications.fallback{reason=owner}` increments. No recipient at all records
  `awap.sla.notification.skipped{reason=no_recipient}` and an audit skip row. Configured contacts
  are validated against the owning tenant on save (`SlaContactPolicyService`); the admin API is
  `GET/PUT /api/v1/admin/sla-contact-policy` (requires `USER_MANAGE` and a tenant or system admin
  role, a tenant admin cannot target another tenant).
- **Deduplication**: `sla_notification_dedupes` carries the unique `(tenant_id, dedupe_key)` marker
  where `dedupe_key` is `SLA_WARNING:<deadlineId>` or `SLA_BREACH:<deadlineId>` and `deadlineId` is
  `<TASK|PROCESS>:<subjectId>:<deadlineEpochMillis>`. A replayed or concurrent trigger claims
  nothing, so each deadline produces at most one warning and one breach per recipient; the same
  key is passed as the notification business key so the delivery dedupe window agrees.
- **State checks**: terminal tasks, paused workflows and paused/terminal process instances emit
  nothing. Suppressed recipients are skipped before any provider call with
  `awap.sla.notification.skipped{reason=suppressed}` and an audit reason.
- **Templates**: `sla-warning` and `sla-breach` are seeded for existing tenants in V76 and have
  built-in en/tr fallbacks in `NotificationTemplateRenderer`. Both locales keep the placeholder
  set `{{title}}`, `{{deadlineAt}}`, `{{link}}`; variables carry only the task or process reference,
  the title string, the deadline instant and a relative link, never an email address or token.
- **Pipeline and audit**: each scheduled notification writes one `NOTIFICATION_REQUESTED` outbox
  row and one `SLA_NOTIFICATION_SCHEDULED` audit row (`OrganizationAuditEvent`, entity type
  `SLA_NOTIFICATION`); skipped recipients record `SLA_NOTIFICATION_SKIPPED` with the reason.
  Delivery uses the existing notification retry and DLQ pipeline: a retryable channel failure
  schedules the next attempt, a permanent failure marks the delivery failed and emits
  `NOTIFICATION_DLQ`. Scheduled notifications increment `awap.sla.notifications{eventType}`.

## Tenant channel preferences (issue #633)

Tenant administrators manage `/api/v1/admin/notification-preferences` (`GET`/`PUT`, requires
`USER_MANAGE` and a `TENANT_ADMIN` or `SYSTEM_ADMIN` role). Preferences are stored per event
category (`SECURITY`, `SLA`, `TASK`, `WORKFLOW`, `SYSTEM`) and channel
(`EMAIL`, `SMS`, `PUSH`, `WEB`, `WEBHOOK`, `SLACK`, `TEAMS`) in `notification_preferences` with
tenant RLS and partial unique indexes for tenant defaults and optional per-user rows. Absent rows
mean the documented default: `EMAIL` and `WEB` enabled for every category, every other channel
disabled. `SECURITY` is mandatory: an attempt to disable it returns 400 and the resolver always
keeps a dispatch channel (EMAIL fallback) even if all toggles were disabled. `NotificationService`
invokes the resolver before dispatch, falling back deterministically `EMAIL` then `WEB` when the
requested channel is disabled, and records
`awap_notification_preferences_applied_total{category,requested,channel,reason}`. Updates invalidate
the in-process tenant cache and write an audited `NOTIFICATION_PREFERENCES_UPDATED` event.
