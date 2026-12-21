# AI HITL handover to an APPROVAL task (issue #288)

When an AI node's confidence falls below the threshold, the engine no longer creates a generic
task. It creates a real APPROVAL task with the APPROVAL node semantics:

| Contract | Behaviour |
|---|---|
| Task type | `Task.taskType = APPROVAL` (migration V58; existing rows default to `GENERIC`). |
| Linkage | `tasks.node_execution_id` stores the AI node execution that produced the low-confidence decision. |
| Approvers | `config.approvers` is required for `APPROVAL`, `AI` and `AI_TASK` nodes; publishing without one fails with `400`. The first resolvable `role:` approver becomes the assignee. |
| SLA | `config.approvalSlaMinutes` (default 60, bounded to one week) becomes `tasks.escalate_at` with `sla_source = APPROVAL` and `sla_target_minutes` = the configured target. The existing escalation scheduler consumes it. See "Task-level SLA" below for TASK nodes and precedence. |
| Idempotency | The task is reused when the same node execution is evaluated again; no duplicate task rows. |
| Decision | `approve` publishes `TASK_COMPLETED` with a `NodeCompletedEvent`, which completes the linked node and advances the workflow. `reject` publishes `NODE_REJECTED`; the engine fails the node and instance deterministically and never resumes the node. Wrong approvers are rejected by the decision-rights check. |
| Duplicate decision | A second decision is rejected deterministically with `409` by the Task state machine and publishes no second completion. |

## Approval/resume contract (issue #304)

- `TASK_COMPLETED` is the only event that resumes a linked AI node. The consumer calls
  `WorkflowEngineService.onNodeCompleted`, which completes the `WAITING` node, moves a `WAITING`
  instance back to `RUNNING`, and evaluates outgoing transitions.
- Replaying the completion event is idempotent: an already-`COMPLETED` execution is not saved or
  advanced twice, which also makes an engine restart after approval safe.
- `NODE_REJECTED` is a separate topic (`workflow.task.rejected.events`) and handler. It fails the
  node and transitions the instance to `FAILED` (`AI_HITL_REJECTED`); it can never be parsed as a
  completion.
- Missing approver configuration fails at publish time; a wrong approver is rejected before any
  decision is persisted. Concurrent/duplicate decisions are serialized by the task state machine.

Tests: `WorkflowEngineServiceTest` (resume exactly once, rejection terminal path, idempotent
rejection) and `TaskServiceTest` (one completion on approve, rejection event, duplicate approval,
wrong approver).

## Node configuration

```json
{
  "type": "AI_TASK",
  "id": "ai-decision",
  "config": {
    "action": "CLASSIFY",
    "prompt": "Classify the request",
    "approvers": ["role:TENANT_ADMIN"],
    "approvalSlaMinutes": 60
  }
}
```

## Copilot approval panel (Phase 9)

The SPA approval panel is the human side of the two-step flow:

1. **Propose.** The first request returns a tenant/user-scoped `proposalId`, the SHA-256 payload hash
   and an expiry. Nothing is created.
2. **Review.** The panel renders the proposed action, workflow instance, title/description, payload
   hash and idempotency key before approval.
3. **Approve.** The second request sets `confirm: true`, echoes the same proposal id/hash and reuses
   the original idempotency key. A replay returns the original approval task instead of creating a
   second one.
4. **Reject.** Rejecting is local: no request is sent and no approval, task decision or workflow start
   occurs.

No-answer and low-confidence Copilot responses also require human review; the UI links to the task
inbox instead of inventing an approval task. Tests: `useCopilot.test.tsx` (same-key approval, reject
sends no action) and `phase-9-ai-copilot.spec.ts` (T9-03/T9-04).

The same panel confirms every other high-risk action (start workflow, task decision, assignment,
notification) with the same rule introduced for approvals: the confirm click echoes the preview's
`proposalId`/`proposalHash`, and a missing or expired proposal shows a re-preview message instead of
sending a flag-only request (issue #536). Each confirmed execution records `proposalId`,
`proposalHash`, `proposalAction`, `proposalExpiresAt` and `decision` in its audit row. See
`docs/ai-copilot.md` ("Proposal-bound high-risk execution") for the full error-code table.

## Migration

`V58__task_type_and_approval_linkage.sql` adds `tasks.task_type` with a `GENERIC` default and a
`(tenant_id, task_type, status)` index. No existing task changes meaning; only new APPROVAL tasks
carry the explicit type.

## Task-level SLA (issue 625)

Every task can carry its own SLA deadline independent of approval nodes:

- **TASK nodes**: `config.taskSlaMinutes` (optional integer, 1 to 10080 minutes). The definition
  validator rejects zero, negative, non-integer and over-limit values at save time with `400`
  (400 `AWAP-COMMON-0002`; the node is named in the message). The task handler forwards the value into
  task creation and the task stores `escalate_at = created_at + minutes` in UTC, with
  `sla_source = TASK` and `sla_target_minutes` set to the target.
- **Manual task creation**: `POST /api/v1/tasks` accepts the same optional `taskSlaMinutes` and
  applies the same bounds and semantics. A client cannot pass a deadline instant; `escalate_at`
  is always derived on the server from the minutes value and `sla_source` is `TASK`.
- **APPROVAL / AI HITL tasks**: the approval SLA (`approvalSlaMinutes`) sets `escalate_at` with
  `sla_source = APPROVAL` and `sla_target_minutes` = the configured approval target.
- **Manual escalation**: `POST /api/v1/tasks/{id}/escalate` restarts a one-hour window with
  `sla_source = MANUAL` and `sla_target_minutes = 60`.

### Precedence

When both an approval SLA and a task SLA apply to the same task, the **approval SLA wins**: a task
created by an APPROVAL/AI node keeps its approval deadline, source `APPROVAL` and approval target.
A task SLA applies only when no approval deadline is present. `TaskSla.resolve` implements this
rule in one place and both orders are covered by `TaskSlaTest`. The `sla_source` column (migration
V73) plus the `slaSource`/`slaTargetMinutes` fields on `TaskResponse` and the lifecycle/escalation
event metadata let reporting and the inbox tell approval, task and manual SLAs apart; legacy rows
and payloads without a source keep a `null` source and escalate unchanged.

### Reassignment

Reassigning or escalating a task never resets the deadline or the source unless the caller uses
the manual escalate endpoint: `reassign` preserves `escalate_at`, `sla_source` and
`sla_target_minutes` before and after the deadline. Clearing a finished task's deadline is the
reminder work in issue 626.

UI: the task inbox SLA countdown already renders from the server-provided deadline; with the new
fields it shows the same countdown and overdue state without a negative countdown, driven by the
shared server clock (`TaskInbox.sla.test.tsx`). Tests: `TaskSlaTest`, `TaskServiceSlaTest`,
`TaskNodeSlaHandlerTest`, `TaskControllerWebMvcTest` (SLA fields, 400 on invalid target, client
deadline ignored), `TaskSlaIT` (V73 columns, constraints, indexes), `TaskInbox.sla.test.tsx`.

## Task reminders (issue 626)

A task with an SLA can also carry reminder offsets so assignees are reminded before the deadline:

- **Configuration**: `reminderOffsetsMinutes` on `POST /api/v1/tasks` (requires `taskSlaMinutes`)
  and on the `config` of `TASK`, `APPROVAL`, `AI` and `AI_TASK` nodes. Offsets are positive,
  strictly ascending, each shorter than the SLA target and at most five per task; invalid values
  are rejected with `400` at definition save or task creation time.
- **Scheduling**: `TaskService` stores the offsets as CSV on `tasks.sla_reminder_offsets_minutes`
  and the earliest reminder instant (deadline minus the largest offset) as
  `tasks.sla_reminder_due_at`. Terminal transitions (complete, approve, reject, cancel) clear the
  pending instant so no reminder fires for a closed task.
- **Scheduler**: `TaskReminderScheduler` ticks every `awap.task.reminder-interval-ms` (default
  30000 ms), claims due rows with `FOR UPDATE SKIP LOCKED`, skips terminal tasks and tasks whose
  workflow instance is `PAUSED`, claims the durable `(task_id, offset_minutes)` marker in
  `task_reminder_sends` and writes one `TASK_REMINDER` outbox event per offset in the same
  transaction. Reminder instants already in the past at creation fire on the next tick only if
  their instant has arrived; future instants wait. Reminders whose instant is in the future are
  never published early.
- **Notifications**: `TASK_REMINDER` maps to the `task-reminder` template with `title`,
  `deadlineAt` and `link` (`/tasks?task=<id>`) variables. The notification business key carries an
  `offset:<minutes>` suffix so each offset deduplicates separately; a missing template falls back
  to the generic template and increments `awap.notification.producer.template-fallback`.
- **Failure behaviour**: the marker insert and the outbox write share one transaction, so a
  provider or publish failure rolls both back and is retried on the next tick without a lost or
  duplicated reminder. Metrics: `awap.task.reminder.sent` (`source`), `awap.task.reminder.skipped`
  (`reason`: terminal, paused, not_due, duplicate) and `awap.task.reminder.failed` (`source`).
- **Migration**: V74 adds the two `tasks` columns, the partial index
  `idx_tasks_reminder_due`, the `task_reminder_sends` table with RLS and seeds the `task-reminder`
  template for existing tenants (`NotificationTemplateRenderer` keeps the code fallback).

## Customer SLA notifications (issue 628)

Task SLA reminder offsets and process SLA warning offsets also trigger customer-facing
`SLA_WARNING` notifications, and every recorded breach triggers one `SLA_BREACH` notification per
recipient. The tenant admin endpoint `GET/PUT /api/v1/admin/sla-contact-policy` configures recipient
user ids and an optional channel; empty configuration notifies the tenant admins and falls back to
the tenant owner when none exist. One durable per-deadline marker per event type prevents duplicate
warnings or breaches, suppressed recipients are skipped with an audit reason, and every scheduled or
skipped notification leaves an audit record. See `docs/notification-producers.md` for the matrix
and metrics.
