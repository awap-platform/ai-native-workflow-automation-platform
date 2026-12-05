-- Issue #423: refresh-token families with reuse detection.
--
-- Every rotation keeps the family of the login session: one family per login. Presenting a token
-- that was already rotated means the family is compromised, so the whole family is revoked.
-- `replaced_at` records when a token was rotated; it drives the short grace window that keeps two
-- browser tabs from logging a user out.

ALTER TABLE refresh_tokens ADD COLUMN family_id UUID NOT NULL DEFAULT gen_random_uuid();
ALTER TABLE refresh_tokens ADD COLUMN replaced_by UUID;
ALTER TABLE refresh_tokens ADD COLUMN replaced_at TIMESTAMPTZ;
ALTER TABLE refresh_tokens ADD COLUMN reuse_detected BOOLEAN NOT NULL DEFAULT false;

-- Existing rows each become their own family (the column default is evaluated per row).
CREATE INDEX idx_refresh_tokens_family_id ON refresh_tokens(family_id);

DROP FUNCTION awap_find_refresh_token(VARCHAR);

CREATE FUNCTION awap_find_refresh_token(p_hash VARCHAR)
RETURNS TABLE(
  id uuid, tenant_id uuid, user_id uuid, token_hash varchar,
  expires_at timestamptz, revoked boolean, created_by uuid,
  family_id uuid, replaced_by uuid, replaced_at timestamptz, reuse_detected boolean
)
LANGUAGE sql
SECURITY DEFINER
SET search_path = public
AS $$
  SELECT r.id, r.tenant_id, r.user_id, r.token_hash, r.expires_at, r.revoked, r.created_by,
         r.family_id, r.replaced_by, r.replaced_at, r.reuse_detected
  FROM refresh_tokens r WHERE r.token_hash = p_hash
$$;

-- Atomically retires one token and points it at its replacement. Returns false when another
-- request won the race (or the token expired in between), which the service treats as reuse.
CREATE FUNCTION awap_claim_refresh_token(
  p_id UUID, p_replacement UUID, p_replaced_at TIMESTAMPTZ)
RETURNS boolean
LANGUAGE sql
SECURITY DEFINER
SET search_path = public
AS $$
  WITH updated AS (
    UPDATE refresh_tokens
    SET revoked = true, replaced_by = p_replacement, replaced_at = p_replaced_at
    WHERE id = p_id AND revoked = false AND expires_at > now()
    RETURNING 1
  )
  SELECT EXISTS (SELECT 1 FROM updated)
$$;

-- Revokes every still-active token of a family and optionally records the compromise flag.
-- Returns the number of tokens it revoked (0 when the family had already been revoked).
CREATE FUNCTION awap_revoke_refresh_family(p_family UUID, p_mark_reuse BOOLEAN)
RETURNS int
LANGUAGE sql
SECURITY DEFINER
SET search_path = public
AS $$
  WITH updated AS (
    UPDATE refresh_tokens
    SET revoked = true, reuse_detected = reuse_detected OR p_mark_reuse
    WHERE family_id = p_family AND revoked = false
    RETURNING 1
  )
  SELECT count(*)::int FROM updated
$$;

GRANT EXECUTE ON FUNCTION awap_find_refresh_token(VARCHAR) TO awap_app;
GRANT EXECUTE ON FUNCTION awap_claim_refresh_token(UUID, UUID, TIMESTAMPTZ) TO awap_app;
GRANT EXECUTE ON FUNCTION awap_revoke_refresh_family(UUID, BOOLEAN) TO awap_app;
