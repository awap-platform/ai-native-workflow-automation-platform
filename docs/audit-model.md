# Audit trail model

The immutable audit trail records every privileged change and every rejected public signup. It lives
in `organization_audit_events` and is append-only: the application never updates or deletes a row, and
retention is the only thing that removes one (issue #534).

## Two scopes, one table

| Column | Meaning |
| --- | --- |
| `scope` | `TENANT` for a tenant's own trail, `PLATFORM` for an event that happened before a tenant existed. |
| `tenant_id` | The owning tenant. `PLATFORM` rows carry the platform key (`00000000-0000-0000-0000-000000000000`) so the column stays `NOT NULL`; `TENANT` rows always carry a real tenant. |
| `action` | `TENANT_SIGNUP_REQUESTED`, `TENANT_SIGNUP_VERIFIED`, `TENANT_SIGNUP_REJECTED`, `USER_ROLE_CHANGED`, … |
| `new_value` | Free-form detail. Signup rejections keep `reason=<code>` only — never the raw address. |

Two constraints keep the pairing honest:

- `organization_audit_scope_check` limits `scope` to `TENANT` / `PLATFORM`.
- `organization_audit_scope_tenant_check` binds `PLATFORM` to the platform key and `TENANT` to any
  other value, so a row cannot claim one scope and carry the other's tenant.

The literal platform key exists once, in `awap_platform_tenant_id()`. No Java code knows it.

## Writing

| Path | Scope written | Why |
| --- | --- | --- |
| `awap_record_tenant_signup_audit(tenant, action, detail, actor)` | `PLATFORM` when `tenant` is `NULL`, otherwise `TENANT` | Signup happens before a tenant context exists, so a `SECURITY DEFINER` function is the only writer that can insert without a bound tenant. |
| The JPA path (`OrganizationAuditEvent`) | `TENANT` | Every other audit row belongs to the tenant that performed the change. |

`awap_admin` has **no** INSERT policy and no INSERT grant: the function is the only way to write a
platform row, and it is owned by the migration role.

## Reading

| Reader | Role | Sees |
| --- | --- | --- |
| `AdminConsoleService.audit` / `exportAudit` | `awap_app` with `awap.tenant_id` bound | That tenant's `TENANT` rows only. |
| `PlatformAuditReader.page` / `export` | `awap_app`, then `SET LOCAL ROLE awap_admin` | `PLATFORM` rows, plus the rows of the tenant bound in that transaction (a `SYSTEM_ADMIN` reading one tenant's console sees both). |

`awap_admin` is a `NOLOGIN` database role that `awap_app` may assume for one transaction
(`set_config('role', 'awap_admin', true)`, the same transaction-local mechanism as the tenant binding).
The policy is qualified with `current_user = 'awap_admin'` on purpose: a policy written only as
`TO awap_admin` would also apply to every *member* of that role, and `awap_app` is a member — a plain
tenant session would then inherit the platform policy and read the whole platform trail.

The assumption is transaction-local: after commit or rollback the connection is `awap_app` again and
sees no platform rows.

## API

| Endpoint | `scope` | Behaviour |
| --- | --- | --- |
| `GET /api/v1/admin/audit` | `TENANT` (default) / `PLATFORM` | Keyset page, `limit` between 1 and 100, `cursor` opaque. |
| `GET /api/v1/admin/audit/export` | same | CSV bounded to 10 000 rows, `X-AWAP-Export-Truncated` reports the cap. |

Every entry carries `scope`, so a consumer never has to infer it from the tenant. Both endpoints keep
the existing `USER_MANAGE` authority and the console's admin-role check; a caller that is not an
administrator is refused before any query runs.

These are **not** actuator endpoints. The `/actuator/*` surface is unchanged and the assertions in
`docs/observability-dod.md` (issue #528) still hold.

## Retention

| Scope | Window | Owner |
| --- | --- | --- |
| `PLATFORM` | 400 days (`awap.audit.platform-retention-days`, `AUDIT_PLATFORM_RETENTION_DAYS`) | `AuditRetentionScheduler`, nightly at 03:45 |
| `TENANT` | The tenant's own policy | Not this job — it never touches `TENANT` rows |

The job calls `awap_purge_platform_audit(cutoff)`, a `SECURITY DEFINER` helper that deletes
`scope = 'PLATFORM' AND created_at < cutoff` and returns the row count. It goes through a function
because `awap_app` holds `DELETE` on the table but has no DELETE policy: a direct delete would remove
nothing and still look successful. The cutoff is strictly exclusive, the counter
`awap.audit.retention.purged{scope="PLATFORM"}` reports what was removed, and a zero-row run publishes
nothing.

## Subject erasure redaction (issue 651)

The trail stays append-only for the application role. A verified data subject erasure is the single
permitted redaction: `awap_redact_subject_audit(tenant, subject)`, a `SECURITY DEFINER` function
owned by the migration role with a pinned search path, clears `actor_id`, `old_value` and
`new_value` of the subject's rows while `action`, `entity_type`, `entity_id` and `created_at` stay
for the legal retention obligation. The function counts only rows that still carry a value, so a
resumed erasure does not recount an already redacted row. The caller plane is the erasure service;
`awap_app` holds no UPDATE policy on the table.

## Migration notes

`V70__audit_event_scope.sql` adds the column nullable, backfills in 1 000-row batches with
`SKIP LOCKED` (so a concurrent insert is never blocked), then applies `SET NOT NULL`, the constraints,
the index `(scope, tenant_id, created_at DESC, id DESC)`, the role, the policy and the functions. The
backfill is idempotent and is exercised on rows that predate the migration
(`AuditScopePostgresIT`).

A compatibility view `platform_audit_events` is kept for one release for dashboards that still query
the platform key directly. It is declared `security_invoker = true`, so it applies the caller's
policies instead of the owner's.
