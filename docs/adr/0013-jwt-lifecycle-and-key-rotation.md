# ADR-0013: Harden the access-token lifecycle (claims, revocation, key rotation)

- **Status:** Accepted
- **Date:** 2026-11-29
- **Issue:** #405
- **Related:** #402 (logout), #403 (refresh CSRF), `docs/secret-rotation.md`,
  `docs/session-lifecycle.md`

## Context

The identity service signed every access token with one static HMAC secret and verified it with no
`issuer`, no `audience` and no `jti`:

- **No revocation.** `logout` revoked only the refresh token, so the access token stayed valid for
  its full TTL (10 minutes in prod).
- **No rotation.** Changing `JWT_SECRET` logged everyone out at once, so in practice it was never
  rotated and a leaked secret was permanent.
- **No audience isolation.** Any service sharing the symmetric secret could mint tokens this
  service would accept.
- **No token identity.** Incident response could not revoke "that one token".

## Decision

1. **Required claims.** Access tokens now carry `iss` (`awap-identity` by default), `aud`
   (`awap-api`), a random `jti`, `nbf` (5 s back-dated) and standard `iat`/`exp`. Verification
   requires the issuer and audience with a 30 s clock skew.
2. **Key selection by `kid`.** `awap.security.jwt.keys` is a `kid → secret` map and `active-kid`
   selects the signing key. The parser resolves the key from the token header through a fixed map;
   an unknown `kid` is rejected and never falls back to the active key. `JWT_SECRET` remains the
   `k1` value for backward compatibility while an operator has not configured an explicit map.
3. **Startup validation.** `active-kid` must exist, every configured key must be at least 32 bytes,
   and blank keys are rejected with a clear message.
4. **Revocation.** On `logout` the controller parses the access token and stores
   `jwt:deny:{jti}` in Redis with a TTL equal to the token's remaining lifetime. The authentication
   filter checks the denylist after signature/claim validation. A Caffeine cache stores locally
   denied JTIs until they expire, so the node that performed the logout does not re-read Redis.
5. **Fail-closed denylist.** If Redis is unreachable the lookup reports `UNAVAILABLE` and the token
   is denied. This trades a short availability hit for never silently accepting a revoked token.
6. **Metrics and alerting.** Every rejection increments `awap_jwt_denied_total{reason=...}` with
   reasons `revoked`, `denylist_unavailable`, `expired`, `not_yet_valid`, `bad_issuer`,
   `bad_audience`, `unknown_kid`, `malformed`, `bad_signature` or `invalid` (never token content).
   `AwapJwtDeniedSpike` and `AwapJwtDenylistUnavailable` alerts live in
   `infra/prometheus/alert-rules.yml`.
7. **Rotation.** `docs/secret-rotation.md` documents the add-key → switch-`active-kid` → retire-key
   procedure, including a staging rehearsal checklist.

## Migration note (breaking change)

Tokens issued before this deploy carry no `iss`/`aud`, so they fail verification and users are
logged out once when the release rolls out. This is intentional and preferable to accepting
unscoped tokens; the refresh cookie and re-login recover the session. Tokens without a `jti` that
otherwise verify are accepted but are not individually revocable until they expire (one release
window). The deployment is labelled `breaking-change` in the issue tracker.

## Known limitations / follow-ups

- The denylist stores the Caffeine entry on the node that handled the logout; other replicas still
  read Redis on each request for a revoked token. Positive Redis hits are not cached, because a
  negative cache would delay cross-node revocation.
- HS256 keeps a shared symmetric secret. Moving to RS256/EdDSA with a JWKS endpoint
  (`/api/v1/.well-known/jwks.json`) removes the shared secret from verifiers and is recorded as a
  follow-up issue.
- The `awap.auth.jwt.check` latency timer suggested in the issue is not added; the denylist sits
  behind the same request path already measured by `http_server_requests_seconds`.

## Consequences

- Logout invalidates the access token immediately on the node that handled it and on every replica
  through Redis.
- A leaked key can be rotated without invalidating every session, provided the previous key is kept
  for at least `access + refresh` TTL (7 days by default).
- Cross-service token confusion is blocked by the audience check, and `alg=none`/unsecured tokens
  are rejected because parsing requires a signed JWS.
