# Public tenant onboarding

`POST /api/v1/tenants` is unauthenticated: anybody can ask for a workspace. Issue #424 turned that
from "instant tenant plus usable admin account" into a small, throttled funnel.

## The funnel

| Step | Endpoint | Result |
| --- | --- | --- |
| 1. Request | `POST /api/v1/tenants` | `202` with `status: PENDING_VERIFICATION`, tenant row with FREE quotas |
| 2. Verify | `GET /api/v1/tenants/signup/verify?token=…` | `200` with the activated tenant |
| 3. Resend | `POST /api/v1/tenants/signup/resend` | `202`, at most once per minute per address |
| 4. Sign in | `POST /api/v1/auth/login` | `403 AWAP-IDN-0011` (`TENANT_NOT_VERIFIED`) until step 2 |

Access tokens are issued only after the address is proven, so a signup with somebody else's e-mail
creates a workspace nobody can enter.

## Rules enforced at request time

- **Slug** — `^[a-z0-9](?:[a-z0-9-]{1,38})[a-z0-9]$`, 3–40 characters, and not in the reserved list
  (`admin`, `api`, `app`, `www`, `internal`, `static`, `assets`, `support`, `billing`, `awap`,
  `status`, `docs`, `login`, `signup`, …). Reserved slug is `400 AWAP-IDN-0010`, a malformed one
  `400 AWAP-IDN-0009`.
- **E-mail** — disposable domains are refused (`400`), and a duplicate slug answers with a generic
  `409` that never confirms whether the tenant exists.
- **Budgets** — per IP 3 per hour plus a 5 per 10 minutes burst; per address 1 per day; resend 1 per
  minute. Over budget: `429` with `Retry-After`. Redis unavailable: `503` (fail closed).
- **Proof of work** — optional (`TENANT_SIGNUP_PROOF_OF_WORK=true`), off by default. The client sends
  `X-Awap-Signup-Proof: <nonce>` where `sha256(nonce + ":" + email)` has `difficulty-bits` leading
  zeros.

## Verification tokens

32 random bytes, base64url encoded, stored as SHA-256 only, valid for 24 hours, consumed with a
single conditional `UPDATE` so a token can win exactly once. Unknown token → `404`, reused → `409`,
expired → `410`.

## Verification e-mail

The link is delivered through the notification channel (issue 522), not logged:

| Piece | Value |
| --- | --- |
| Template key | `tenant-signup-verification` (built-in `en`/`tr` copy, overridable per tenant later) |
| Channel | `EMAIL` |
| Variables | `{{tenantName}}`, `{{adminName}}`, `{{verifyUrl}}`, `{{expiresAt}}` |
| Link | `${awap.public-base-url}/register/verify?token=…` |
| Subject | `Confirm your AWAP workspace` |

The message is **enqueued inside the signup transaction** as a durable delivery row (`PENDING`,
due immediately) and the notification retry scheduler performs the provider call after the commit.
A rolled-back signup therefore sends nothing, and a crash after the commit still delivers, because
the row is durable. `TenantSignupVerificationNotifier` binds the new tenant to the transaction
(`set_config('awap.tenant_id', …, true)`) — signup is unauthenticated, so there is no tenant
context to propagate and the RLS policy on `notification_deliveries` would otherwise reject the
insert.

A failure to enqueue does not fail the signup: the tenant stays `PENDING_VERIFICATION`, the
outcome appears as `awap_tenant_signup_total{outcome="delivery_failed",reason="channel"}`, and
`AwapTenantSignupDeliveryFailureRate` fires above a 10 % failure ratio over 30 minutes.

`TENANT_VERIFICATION_LINK_LOGGING=true` logs the full link for local debugging. It stays off
everywhere else; the default log line carries the tenant, the masked address, the expiry and the
token id — never the token.

The resend endpoint issues a fresh token and enqueues a second message through the same template,
under the existing 1/minute throttle.

## Configuration

| Property | Env var | Default |
| --- | --- | --- |
| `awap.tenant-signup.verification-required` | `TENANT_VERIFICATION_REQUIRED` | `true` |
| `awap.tenant-signup.rate-limit.enabled` | `TENANT_SIGNUP_RATE_LIMIT_ENABLED` | `true` |
| `awap.tenant-signup.rate-limit.ip-per-hour` | `TENANT_SIGNUP_IP_PER_HOUR` | `3` |
| `awap.tenant-signup.rate-limit.ip-burst` | `TENANT_SIGNUP_IP_BURST` | `5` |
| `awap.tenant-signup.proof-of-work.enabled` | `TENANT_SIGNUP_PROOF_OF_WORK` | `false` |
| `awap.tenant-signup.log-verification-link` | `TENANT_VERIFICATION_LINK_LOGGING` | `false` |
| `awap.public-base-url` | `AWAP_PUBLIC_BASE_URL` | `http://localhost:3000` |

`infra/docker-compose.yml` sets `TENANT_VERIFICATION_REQUIRED=false` and
`TENANT_SIGNUP_RATE_LIMIT_ENABLED=false`: the local stack and the E2E suite seed tenants through the
public endpoint and sign in immediately. Deployed environments keep both on.

## Operating the signup funnel

Metrics: `awap_tenant_signup_total{outcome, reason}` with `outcome` in `requested`, `verified`,
`resent`, `rejected`, `delivery_failed`; `awap_notification_enqueued_total` (rendered as
`awap_notification_enqueued_total{template}`) counts enqueued deliveries and the notification
retry metrics cover the provider calls. Alerts live in
[`infra/observability/alerts/tenant-signup.rules.yml`](../infra/observability/alerts/tenant-signup.rules.yml):

- `AwapTenantSignupRejectionSpike` — more than 20 rejections in ten minutes; read the `reason` tag.
- `AwapTenantSignupSilent` — no successful request for seven days; the funnel is probably broken.
- `AwapTenantVerificationStalled` — requests arrive but no verification follows; usually e-mail
  deliverability or a wrong verification base URL.
- `AwapTenantSignupDeliveryFailureRate` — more than 10 % of signups in 30 minutes could not enqueue
  their verification message. The signups committed, so nobody in that window can activate; check
  SMTP and `awap.public-base-url`.

Audit trail (`organization_audit_events`, written through `awap_record_tenant_signup_audit`):
`TENANT_SIGNUP_REQUESTED`, `TENANT_SIGNUP_VERIFIED`, `TENANT_SIGNUP_REJECTED` with the reason. A
rejection that happens before a tenant exists is recorded against the nil UUID
(`00000000-0000-0000-0000-000000000000`).

## Deploy guard

Migration `V68` fails when an existing tenant already holds a reserved slug. That is deliberate: a
silent rename would break a live workspace's URLs, so the deploy stops and a human decides.

## API contract

- `POST /api/v1/tenants` answers **`202 Accepted`** with `{ "active": false, "status":
  "PENDING_VERIFICATION", "verificationExpiresAt": … }` while verification is required. A pending
  workspace is not active anywhere the flag is read — the entity, the listings and the API agree
  (issue 529).
- `GET /api/v1/tenants/signup/verify?token=…` and `POST /api/v1/tenants/signup/resend` are
  **anonymous** endpoints: the person clicking the link in the e-mail has no session yet. Without
  that exemption the link answers `401` and the workspace can never be activated from a browser.
- `POST /api/v1/tenants/signup/resend` is throttled to one call per minute per address and answers
  `429` with `Retry-After`. A resend for an already-verified workspace answers `202` and sends
  nothing.

## Browser journey

The production path is covered end to end by
[`frontend/e2e/tenant-verification.spec.ts`](../frontend/e2e/tenant-verification.spec.ts): register →
"check your inbox" → read the link from the local SMTP sink → activate → sign in → replay the link
(409, "already used") → resend twice (second is 429). It runs in the `Tenant Verification` workflow
against [`infra/docker-compose.verification.yml`](../infra/docker-compose.verification.yml), which
turns verification on and adds MailHog; the default stack keeps verification off so the seeded
tenants stay usable. The helper never prints a raw token.

## Refresh inside the grace window

`POST /api/v1/auth/refresh` is idempotent for `awap.auth.refresh-grace-seconds` (10 s): a second call
with the same refresh token returns **the same refresh token** while the first response is still in
flight. The access token is minted per call, because two responses must not share a `jti`. Outside the
window the token is treated as a replay and the whole family is revoked (issue 423). The replay is
counted in `awap_auth_refresh_idempotent_hits_total`; the mechanics are in
[`RefreshIdempotencyCache`](../backend/identity/src/main/java/com/awap/identity/infrastructure/RefreshIdempotencyCache.java)
and runbook O36.
