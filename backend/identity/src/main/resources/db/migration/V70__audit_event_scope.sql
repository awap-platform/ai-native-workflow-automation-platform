-- Issue #534: give pre-tenant signup rejections their own scope in the audit trail.
--
-- Before this migration the definer function stored a rejection that happens before a tenant exists
-- against the nil UUID so the row satisfied `tenant_id NOT NULL`. Those rows mixed platform-level
-- events into a tenant-scoped, RLS-protected table: no application path could read them, retention
-- had no owner, and analytics had to know the magic value.
--
-- The model now is explicit: every row carries `scope`, `PLATFORM` rows are readable only through the
-- dedicated `awap_admin` role, and retention deletes platform rows on its own window.

-- 1. The platform key exists exactly once, as a function rather than a literal repeated in code.
CREATE FUNCTION awap_platform_tenant_id() RETURNS uuid
  LANGUAGE sql IMMUTABLE
AS $$ SELECT '00000000-0000-0000-0000-000000000000'::uuid $$;

-- 2. Add the column nullable: no table rewrite, no long lock on a live audit table.
ALTER TABLE organization_audit_events ADD COLUMN scope VARCHAR(16);

-- 3. Batched, idempotent backfill. 1 000 rows per iteration with SKIP LOCKED so a concurrent insert
--    is never blocked by the migration; the loop stops when a pass moves nothing.
DO $$
DECLARE moved INT;
BEGIN
  LOOP
    WITH target AS (
      SELECT id FROM organization_audit_events
       WHERE scope IS NULL
       ORDER BY created_at, id
       LIMIT 1000
       FOR UPDATE SKIP LOCKED
    )
    UPDATE organization_audit_events e
       SET scope = CASE
                     WHEN e.tenant_id = awap_platform_tenant_id() THEN 'PLATFORM'
                     ELSE 'TENANT'
                   END
      FROM target t
     WHERE e.id = t.id;
    GET DIAGNOSTICS moved = ROW_COUNT;
    EXIT WHEN moved = 0;
  END LOOP;
END $$;

ALTER TABLE organization_audit_events ALTER COLUMN scope SET DEFAULT 'TENANT';
ALTER TABLE organization_audit_events ALTER COLUMN scope SET NOT NULL;

-- 4. Scope and tenant can never disagree: a PLATFORM row keeps the platform key, a TENANT row a real
--    tenant. Enforcing it in the table means no writer can create an ambiguous row.
ALTER TABLE organization_audit_events
  ADD CONSTRAINT organization_audit_scope_check
    CHECK (scope IN ('TENANT', 'PLATFORM')),
  ADD CONSTRAINT organization_audit_scope_tenant_check
    CHECK ((scope = 'PLATFORM' AND tenant_id = awap_platform_tenant_id())
        OR (scope = 'TENANT' AND tenant_id <> awap_platform_tenant_id()));

-- 5. The admin-wide keyset read: scope first, then tenant, then the ordering columns.
CREATE INDEX idx_organization_audit_scope
    ON organization_audit_events (scope, tenant_id, created_at DESC, id DESC);

-- 6. Dedicated NOLOGIN role. It is a database read path, never a product permission: `awap_app`
--    assumes it with a transaction-local SET LOCAL ROLE and loses it on commit.
DO $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'awap_admin') THEN
    CREATE ROLE awap_admin NOLOGIN;
  END IF;
END $$;
GRANT awap_admin TO awap_app;
GRANT USAGE ON SCHEMA public TO awap_admin;
GRANT SELECT ON organization_audit_events TO awap_admin;

-- 7. Second policy. Policies are ORed per command, so `awap_admin` sees PLATFORM rows plus the tenant
--    rows of whatever tenant is bound in the same transaction — never another tenant's.
--
--    The `current_user` term is not redundant: a policy written as `TO awap_admin` also applies to
--    every *member* of that role (policies match by `pg_has_role(..., 'MEMBER')`), and `awap_app` is a
--    member so it can assume the role. Without this term a plain tenant session would inherit the
--    platform policy and read the whole platform trail. The qual makes the assumption of the role —
--    not membership in it — the thing that grants the rows.
CREATE POLICY organization_audit_platform_read ON organization_audit_events
    FOR SELECT TO awap_admin
    USING (scope = 'PLATFORM' AND current_user = 'awap_admin');

-- 8. The writer stays the only insert path (SECURITY DEFINER, no INSERT policy for awap_admin) and
--    now records the scope explicitly.
CREATE OR REPLACE FUNCTION awap_record_tenant_signup_audit(
  p_tenant UUID, p_action TEXT, p_detail TEXT, p_actor UUID DEFAULT NULL)
RETURNS void
LANGUAGE sql
SECURITY DEFINER
SET search_path = public
AS $$
  INSERT INTO organization_audit_events
    (id, scope, tenant_id, entity_type, entity_id, action, old_value, new_value, actor_id, created_at)
  VALUES
    (gen_random_uuid(),
     CASE WHEN p_tenant IS NULL THEN 'PLATFORM' ELSE 'TENANT' END,
     COALESCE(p_tenant, awap_platform_tenant_id()),
     'TENANT',
     COALESCE(p_tenant, awap_platform_tenant_id()),
     p_action, NULL, p_detail, p_actor, now())
$$;

-- 9. Retention deletes through a definer function: `awap_app` holds DELETE on the table but has no
--    DELETE policy, so a naive delete would silently remove nothing.
CREATE FUNCTION awap_purge_platform_audit(p_cutoff TIMESTAMPTZ)
RETURNS integer
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE removed INT;
BEGIN
  DELETE FROM organization_audit_events
   WHERE scope = 'PLATFORM' AND created_at < p_cutoff;
  GET DIAGNOSTICS removed = ROW_COUNT;
  RETURN removed;
END $$;

GRANT EXECUTE ON FUNCTION awap_record_tenant_signup_audit(UUID, TEXT, TEXT, UUID) TO awap_app;
GRANT EXECUTE ON FUNCTION awap_purge_platform_audit(TIMESTAMPTZ) TO awap_app;

-- 10. One-release compatibility for dashboards that still query the nil UUID. `security_invoker`
--     keeps the caller's policies in force instead of the view owner's.
CREATE VIEW platform_audit_events WITH (security_invoker = true) AS
  SELECT * FROM organization_audit_events WHERE scope = 'PLATFORM';

-- The view is a read convenience, not a bypass: `security_invoker` makes PostgreSQL apply the
-- caller's policies, so a tenant session still sees nothing and `awap_admin` sees the platform rows.
GRANT SELECT ON platform_audit_events TO awap_app;
GRANT SELECT ON platform_audit_events TO awap_admin;
