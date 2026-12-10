-- Issue #523: a revoked refresh-token family must also end its access tokens.
--
-- The access token's `jti` is recorded on the refresh-token row that was issued with it, so a
-- family revocation can find every still-valid access token of that login session. Everything here
-- runs on the unauthenticated reuse/logout path, which has no tenant context: the lookup function
-- is SECURITY DEFINER, like the other awap_* helpers.

ALTER TABLE refresh_tokens ADD COLUMN access_jti UUID;
ALTER TABLE refresh_tokens ADD COLUMN access_expires_at TIMESTAMPTZ;

CREATE INDEX idx_refresh_tokens_family_access_jti
    ON refresh_tokens (family_id)
    WHERE access_jti IS NOT NULL;

-- The entity now maps the two new columns, so the row-returning lookup has to carry them too
-- (Hibernate fails a native result that misses a mapped column).
DROP FUNCTION awap_find_refresh_token(VARCHAR);

CREATE FUNCTION awap_find_refresh_token(p_hash VARCHAR)
RETURNS TABLE(
  id uuid, tenant_id uuid, user_id uuid, token_hash varchar,
  expires_at timestamptz, revoked boolean, created_by uuid,
  family_id uuid, replaced_by uuid, replaced_at timestamptz, reuse_detected boolean,
  access_jti uuid, access_expires_at timestamptz
)
LANGUAGE sql
SECURITY DEFINER
SET search_path = public
AS $$
  SELECT r.id, r.tenant_id, r.user_id, r.token_hash, r.expires_at, r.revoked, r.created_by,
         r.family_id, r.replaced_by, r.replaced_at, r.reuse_detected,
         r.access_jti, r.access_expires_at
  FROM refresh_tokens r WHERE r.token_hash = p_hash
$$;

GRANT EXECUTE ON FUNCTION awap_find_refresh_token(VARCHAR) TO awap_app;

-- Every token of a family that remembers an access token. It returns whole rows (like
-- awap_find_refresh_token) so the caller maps them to the entity without a bespoke projection, and
-- it is SECURITY DEFINER because the reuse/logout path has no tenant context.
CREATE FUNCTION awap_find_refresh_family_access_tokens(p_family UUID)
RETURNS SETOF refresh_tokens
LANGUAGE sql
SECURITY DEFINER
SET search_path = public
AS $$
  SELECT * FROM refresh_tokens
  WHERE family_id = p_family AND access_jti IS NOT NULL
$$;

GRANT EXECUTE ON FUNCTION awap_find_refresh_family_access_tokens(UUID) TO awap_app;
