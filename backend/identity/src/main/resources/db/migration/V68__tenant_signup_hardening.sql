-- Issue #424: harden public tenant onboarding.
--
-- A public, unauthenticated endpoint used to create a login-ready tenant and admin account in a
-- single call. Signup now starts as PENDING_VERIFICATION, the admin cannot log in until the address
-- is proven, and slugs that would squat infrastructure names are rejected before anything is
-- written.

ALTER TABLE tenants ADD COLUMN signup_status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE';
ALTER TABLE tenants ADD COLUMN verified_at TIMESTAMPTZ;

-- Deploy guard: refuse to start when an existing tenant already squats a reserved slug. Failing the
-- migration is the only safe option — silently renaming a live tenant would break its URLs.
DO $$
DECLARE conflicting TEXT;
BEGIN
  SELECT string_agg(slug, ', ' ORDER BY slug) INTO conflicting
  FROM tenants
  WHERE deleted = false
    AND lower(slug) IN ('admin', 'api', 'app', 'www', 'internal', 'static', 'assets', 'support',
                        'billing', 'awap', 'status', 'docs', 'login', 'signup');
  IF conflicting IS NOT NULL THEN
    RAISE EXCEPTION 'Reserved tenant slug(s) already in use: %', conflicting;
  END IF;
END $$;

CREATE TABLE tenant_verification_tokens (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL REFERENCES tenants(id) ON DELETE CASCADE,
    token_hash VARCHAR(128) NOT NULL UNIQUE,
    email VARCHAR(320) NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    used_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_tenant_verification_tokens_tenant ON tenant_verification_tokens(tenant_id);
CREATE INDEX idx_tenant_verification_tokens_email ON tenant_verification_tokens(email);

ALTER TABLE tenant_verification_tokens ENABLE ROW LEVEL SECURITY;
ALTER TABLE tenant_verification_tokens FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_verification_tokens_select ON tenant_verification_tokens FOR SELECT
    USING (tenant_id = current_setting('awap.tenant_id', true)::uuid);
CREATE POLICY tenant_verification_tokens_insert ON tenant_verification_tokens FOR INSERT
    WITH CHECK (tenant_id = current_setting('awap.tenant_id', true)::uuid);
CREATE POLICY tenant_verification_tokens_update ON tenant_verification_tokens FOR UPDATE
    USING (tenant_id = current_setting('awap.tenant_id', true)::uuid)
    WITH CHECK (tenant_id = current_setting('awap.tenant_id', true)::uuid);

GRANT SELECT, INSERT, UPDATE ON tenant_verification_tokens TO awap_app;

-- Pre-auth lookups: the verify and resend endpoints run without an authenticated tenant context,
-- so the helper functions are the only RLS-bypassing path and they expose exactly one row.
CREATE FUNCTION awap_find_tenant_verification_token(p_hash VARCHAR)
RETURNS TABLE(
  id uuid, tenant_id uuid, token_hash varchar, email varchar,
  expires_at timestamptz, used_at timestamptz, created_at timestamptz
)
LANGUAGE sql
SECURITY DEFINER
SET search_path = public
AS $$
  SELECT t.id, t.tenant_id, t.token_hash, t.email, t.expires_at, t.used_at, t.created_at
  FROM tenant_verification_tokens t WHERE t.token_hash = p_hash
$$;

-- Single-use consumption: only one concurrent verification can win.
CREATE FUNCTION awap_consume_tenant_verification_token(p_id UUID, p_now TIMESTAMPTZ)
RETURNS boolean
LANGUAGE sql
SECURITY DEFINER
SET search_path = public
AS $$
  WITH updated AS (
    UPDATE tenant_verification_tokens SET used_at = p_now
    WHERE id = p_id AND used_at IS NULL AND expires_at > p_now
    RETURNING 1
  )
  SELECT EXISTS (SELECT 1 FROM updated)
$$;

-- Activates a pending tenant exactly once.
CREATE FUNCTION awap_activate_tenant(p_id UUID, p_now TIMESTAMPTZ)
RETURNS boolean
LANGUAGE sql
SECURITY DEFINER
SET search_path = public
AS $$
  WITH updated AS (
    UPDATE tenants SET signup_status = 'ACTIVE', verified_at = p_now, active = true, updated_at = p_now
    WHERE id = p_id AND signup_status = 'PENDING_VERIFICATION' AND deleted = false
    RETURNING 1
  )
  SELECT EXISTS (SELECT 1 FROM updated)
$$;

-- Signup happens before any tenant context exists, so the audit row is written by a definer
-- function rather than through the RLS-protected JPA path.
CREATE FUNCTION awap_record_tenant_signup_audit(
  p_tenant UUID, p_action TEXT, p_detail TEXT, p_actor UUID DEFAULT NULL)
RETURNS void
LANGUAGE sql
SECURITY DEFINER
SET search_path = public
AS $$
  INSERT INTO organization_audit_events
    (id, tenant_id, entity_type, entity_id, action, old_value, new_value, actor_id, created_at)
  VALUES
    (gen_random_uuid(),
     COALESCE(p_tenant, '00000000-0000-0000-0000-000000000000'::uuid),
     'TENANT',
     COALESCE(p_tenant, '00000000-0000-0000-0000-000000000000'::uuid),
     p_action, NULL, p_detail, p_actor, now())
$$;

GRANT EXECUTE ON FUNCTION awap_find_tenant_verification_token(VARCHAR) TO awap_app;
GRANT EXECUTE ON FUNCTION awap_consume_tenant_verification_token(UUID, TIMESTAMPTZ) TO awap_app;
GRANT EXECUTE ON FUNCTION awap_activate_tenant(UUID, TIMESTAMPTZ) TO awap_app;
GRANT EXECUTE ON FUNCTION awap_record_tenant_signup_audit(UUID, TEXT, TEXT, UUID) TO awap_app;
