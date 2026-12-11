# Role model and position-based assignment

Issue #194 introduced explicit role assignment for organization positions. This document
describes the role model, the authority rules, how a position role propagates to identity
accounts, and the audit/outbox contract.

## Task object authorization (issue #400)

`TASK_MANAGE` is a coarse authority; the object-level rule for a specific task is owned by
[`TaskAccessPolicy`](../backend/identity/src/main/java/com/awap/task/domain/TaskAccessPolicy.java)
and documented in [ADR-0011](adr/0011-task-object-authorization.md).

| Role family | Complete | Assign / escalate | View (list, comments, attachments, activity) |
| --- | --- | --- | --- |
| `SYSTEM_ADMIN`, `TENANT_ADMIN`, `MANAGER` | Any task of the tenant | Any task of the tenant | Any task of the tenant |
| `EMPLOYEE`, `OPERATIONS` | Own assigned task, after it is claimed | Own assigned or created task, after it is claimed | Own assigned or created task |
| `SYSTEM` | System-initiated transitions | System-initiated transitions | System-initiated reads |

Any denial returns `403` with `AWAP-TASK-0002` (`TASK_ACCESS_DENIED`). A task with no assignee
must be claimed before it can be completed, assigned or escalated. `GET /api/v1/tasks` is
role-scoped: non-managers see the union of their assigned and created tasks, while
`?scope=tenant` is rejected for them. Strict enforcement is controlled by
`awap.task.strict-authz` (default `true`); see the release runbook for the log-only ramp-up.

## Supported roles

Roles are defined by [`Role`](../backend/identity/src/main/java/com/awap/identity/domain/Role.java)
and ordered from the highest to the lowest authority. The enum declaration order **is** the
authority order: a caller may assign its own role or any constant declared after it.

| Rank | Role           | Key permissions                                                                 |
| ---- | -------------- | ------------------------------------------------------------------------------- |
| 1    | `SYSTEM_ADMIN` | All tenant, user, workflow, instance, task, form and file permissions           |
| 2    | `TENANT_ADMIN` | Tenant user/workflow management, task approval, forms and files                 |
| 3    | `MANAGER`      | Workflow creation, instance read, task approval and task management             |
| 4    | `OPERATIONS`   | Instance read, task management, form management and file upload                 |
| 5    | `EMPLOYEE`     | Instance read, task management and form management (safe default)               |

Permissions are granted by the role itself; there is no per-user permission override.

## Authority rules

- A position always carries a non-null role. Domain construction without a role and the database
  column both default to `EMPLOYEE`.
- A caller can create or change a position role only when the target role is at or below the
  caller's role (`Role.canAssign`). Attempting to assign a higher role returns `403 Forbidden`.
- An unknown caller role is rejected with `403 Forbidden`; an unknown target role in a request body
  is rejected with `400 Bad Request` (RFC 7807 problem details).
- A position identifier from another tenant is never returned: lookups are always scoped by
  `tenant_id` and a foreign identifier produces `404 Not Found`.

The API requires the `USER_MANAGE` authority for all position endpoints.

## Propagation to identity accounts

Every organization member is linked to an identity account by email. When a position role changes:

1. The position row is updated inside a transaction.
2. Every `organization_users` row with that `position_id` is resolved and the matching identity
   user (`users.role`) receives the new role.
3. The access token and refresh token minted on the next login/refresh read the new role from
   `users.role`, so the effective authorities change without invalidating existing sessions.

Creating an organization user with a position applies the position role immediately to an existing
identity account; members without an identity account are left untouched until the account exists.

## Audit and events

Each role change writes:

- an immutable `organization_audit_events` row (tenant, entity type `POSITION`, entity id, action
  `ROLE_CHANGED`, old value, new value, actor id, timestamp);
- an outbox event `organization.position.role_changed` whose payload contains `tenantId`,
  `entityId`, `oldRole`, `newRole` and the `affectedUserIds` list. The outbox row inherits the
  current correlation ID through the shared outbox publisher.

Setting the same role twice is a deterministic no-op: no audit row and no outbox event are written.

### The platform scope (issue #534)

Not every audit row belongs to a tenant: a public signup that is rejected before a tenant exists is a
platform event. Those rows carry `scope = 'PLATFORM'` and are readable only through the `awap_admin`
**database** role, which `awap_app` assumes for the duration of one read transaction. `awap_admin` is
not a product role — it never appears in a token, a permission set or an API contract — and it cannot
insert. See [`docs/audit-model.md`](audit-model.md) for the full model, the policies and the retention
windows.

## Concurrency

`positions.version` is a JPA `@Version` column (migration
[`V52__position_role_assignment.sql`](../backend/identity/src/main/resources/db/migration/V52__position_role_assignment.sql)).
Two concurrent role updates are serialized by the optimistic-lock predicate: the stale writer is
rejected instead of overwriting the newer role, and clients can retry against the fresh version.

## Database migration and backfill

`V20` added the `positions.role` column with the safe `EMPLOYEE` default. `V52` keeps that default
for existing rows, adds the `version` column defaulting to `0`, constrains the persisted values with
`chk_positions_role`, and creates the tenant-isolated audit table (RLS enabled and forced, grants
limited to `awap_app`).

## API surface

| Method | Path                                         | Purpose                                  |
| ------ | -------------------------------------------- | ---------------------------------------- |
| `POST` | `/api/v1/organizations/positions`            | Create a position with a validated role  |
| `PUT`  | `/api/v1/organizations/positions/{id}/role`  | Change a position role and propagate it  |
| `GET`  | `/api/v1/organizations/positions`            | List positions with their roles          |

The OpenAPI contract is in
[`docs/openapi/awap-openapi.yaml`](openapi/awap-openapi.yaml) and is checked for controller
coverage and breaking changes in CI.

## Phase 8 admin console

The identity console uses the same role authority order:

- A role select offers only the caller's role and lower roles; the backend independently rejects
  an escalation with `403`. A self-escalation is rejected explicitly.
- The last `TENANT_ADMIN` or `SYSTEM_ADMIN` cannot be demoted or deleted (`409`), so a tenant
  cannot lock itself out.
- Role changes and user deletions write an immutable `organization_audit_events` row with the
  actor, old value and new value. The audit console reads that trail with keyset pagination.
- A tenant administrator can only read its own tenant. Requesting another tenant returns `403`;
  only `SYSTEM_ADMIN` may cross tenants.
- Invitations enforce the tenant `maxUsers` quota before creating a row (`429`), and the one-time
  token is returned only by the creation response.

See [`ui-ux/phase-8-analytics-admin.md`](ui-ux/phase-8-analytics-admin.md) for the console
behaviour and test map.
