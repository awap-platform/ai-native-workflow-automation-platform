# ADR-0011: Enforce object-level authorization for tasks and approvals

- **Status:** Accepted
- **Date:** 2026-11-28
- **Issue:** #400
- **Related:** #371 (task collaboration), #288 (AI HITL approvals), #297 (Copilot assign-task),
  `docs/role-model.md`, `docs/backend-module-boundaries.md`

## Context

`TaskService` protected approval decisions with an assignee check, but every other lifecycle
transition was actorless: `complete`, `assign`, `reassign`, `escalate` and `list` accepted only a
tenant id. Because `TASK_MANAGE` is granted to `EMPLOYEE` and `OPERATIONS`, any employee of a
tenant could complete, assign or escalate another employee's task, enumerate every task, and read
every comment and attachment through the collaboration endpoints. The Copilot internal tool
endpoint also mapped its `complete` decision onto the actorless overload, so the AI layer inherited
the same gap and completion events were published with `actorId = null`.

This is a broken-object-level-authorization (BOLA/IDOR) defect on the platform's core business
control, plus an audit-trail defect: "who completed this approval?" had no durable answer.

## Decision

1. **One framework-free policy is the single source of truth.** `TaskAccessPolicy` lives in
   `com.awap.task.domain` and encodes the object-level rules for complete, assign, escalate and
   view. It throws the domain exception `TaskAccessDeniedException`; the application layer maps it
   to `ErrorCode.TASK_ACCESS_DENIED` with HTTP 403. The domain therefore stays free of Spring and
   HTTP types, as the architecture rules require.
2. **The actor is threaded through every transition.** `TaskService.complete/assign/reassign/
   escalate` and `TaskCollaborationService.comments/attachments/activity` take the authenticated
   user id and role. Every lifecycle event publishes the acting user id (system-initiated paths use
   the explicit `SYSTEM` role).
3. **The list is role-scoped.** Tenant-wide roles (`SYSTEM_ADMIN`, `TENANT_ADMIN`, `MANAGER`) see
   every task of the tenant. Every other role sees the union of tasks assigned to them and tasks
   they created. `GET /api/v1/tasks?scope=tenant` is reserved for MANAGER and above; `scope=mine`
   is explicit; the default is the role-scoped list.
4. **Collaboration reads require visibility.** Comments, attachments and the activity stream call
   `assertCanView` before returning data; deleting a comment keeps its author check.
5. **The Copilot path passes the caller.** The internal `complete_task` decision passes
   `caller.userId()` and `caller.role()` for all three decisions, and `query_tasks` with
   `mine=false` is restricted to MANAGER and above.

### Rules encoded by the policy

| Role family | Complete | Assign / escalate | View |
| --- | --- | --- | --- |
| `SYSTEM_ADMIN`, `TENANT_ADMIN`, `MANAGER` | Any task in the tenant | Any task in the tenant | Any task in the tenant |
| `EMPLOYEE`, `OPERATIONS` | Assignee only; the task must be claimed | Assignee or creator; the task must be claimed | Assignee or creator |
| `SYSTEM` | System-initiated transitions | System-initiated transitions | System-initiated reads |
| Unauthenticated | 403 | 403 | 403 |

`assigneeId == null` is never completed, assigned or escalated by an unprivileged user: the task
must be claimed first. `createdBy` is nullable on legacy rows; a null creator behaves as "no
creator" and only the assignee rule applies.

## Feature flag and ramp-up

Strict enforcement is controlled by `awap.task.strict-authz` (environment
`FEATURE_TASK_STRICT_AUTHZ`). It defaults to `true`. A deployment may run one release in log-only
mode (`false`), where a would-be denial is logged as a warning and the old behaviour continues, to
measure the impact before enforcing. Log-only mode is never a permanent configuration: the
release runbook and the release checklist require switching it back to `true`.

## Consequences

- Employees can no longer see or act on another employee's task; managers keep tenant-wide access.
- Completion and assignment events always carry the actor, so the notification producer, analytics
  and the audit console can attribute the transition.
- Clients that relied on `GET /tasks` returning the whole tenant for non-managers must pass
  `scope=tenant` (MANAGER+) or rely on the new role-scoped default. The frontend already renders
  the 403 `TASK_ACCESS_DENIED` as a "not allowed to act on this task" state.
- The union list uses two indexed repository queries (assignee, creator) merged in memory; a
  composite index on `(tenant_id, created_by)` is part of the migration review.
