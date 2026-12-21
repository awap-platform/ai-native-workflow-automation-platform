# Enterprise SSO (OIDC and SAML)

Phase 3 adds tenant-scoped single sign-on with OpenID Connect (authorization code + PKCE) and
SAML 2.0 (SP-initiated, HTTP-Redirect request, HTTP-POST assertion consumer service).

## Data model

| Table | Purpose |
|---|---|
| `sso_providers` | Tenant IdP configuration (`OIDC` or `SAML`), role claim, role mappings, default role. RLS-isolated per tenant. |
| `sso_identities` | Link between `(provider, external subject)` and the local `users` row. |
| `sso_auth_requests` | One-time authorization state: SHA-256 of `state`, nonce, PKCE verifier or SAML request id, expiry (10 min) and consumed flag. |
| `sso_assertion_replays` | Platform-wide SAML assertion id replay guard (primary key insert). |

No client secret is stored in the database. `sso_providers.client_secret_ref` holds the name of the
environment/Vault property that contains the secret and is resolved at token-exchange time.

## API

| Method | Path | Auth | Behaviour |
|---|---|---|---|
| `GET` | `/api/v1/auth/sso/{tenantSlug}/providers` | public | Enabled providers for the sign-in page. Unknown tenant returns `[]` to avoid tenant enumeration. |
| `GET` | `/api/v1/auth/sso/{tenantSlug}/providers/{providerId}/start` | public | Creates one-time state and redirects to the IdP. |
| `GET` | `/api/v1/auth/sso/oidc/callback` | public | State + code + PKCE exchange, ID-token validation, JIT provisioning, session cookies, redirect home. |
| `POST` | `/api/v1/auth/sso/saml/acs` | public | Signed assertion validation, replay guard, JIT provisioning, session cookies, redirect home. |
| `POST` | `/api/v1/auth/sso/logout` | authenticated | Revokes the refresh family and access token, clears cookies, returns the OIDC RP-initiated logout URL. |
| `GET`/`POST` | `/api/v1/admin/sso-providers` | `USER_MANAGE` | List and create tenant providers; audited. |
| `PUT`/`DELETE` | `/api/v1/admin/sso-providers/{providerId}` | `USER_MANAGE` | Update and soft-delete; audited. |

## Frontend sign-in

The sign-in page (`frontend/components/auth/LoginCard.tsx`) renders
`frontend/components/auth/SsoProviderSection.tsx`: whenever the tenant slug settles it calls
`GET /api/v1/auth/sso/{tenantSlug}/providers` through `getSsoProviders` in
`frontend/lib/api/sso.ts`. Each enabled provider becomes one button labelled
`Continue with <displayName>` with its protocol (`OIDC` or `SAML`); clicking it navigates the
browser with `window.location.assign` to the absolute `.../providers/{providerId}/start` URL
returned by `ssoStartUrl`, so no token ever touches client code.

- The previous request is aborted and a generation token drops late responses when the tenant
  slug changes or the card unmounts.
- A double click issues exactly one navigation: the clicked button is disabled and a ref guards
  the handler.
- An empty provider list, an unknown tenant (`404`), a non-array payload and malformed JSON all
  render the same neutral message, so the page never reveals whether a tenant exists. A `500` or
  a network failure renders an announced retryable status with a Retry button and never partial
  buttons.
- Provider names are rendered as React text children only, so an angle-bracket display name
  cannot inject markup.
- The backend start endpoint does not accept a `returnTo` parameter; the post-login landing
  path stays the backend configured `awap.public-base-url` home, as before.

## Frontend administration

Tenant administrators open `/admin/sso` (`frontend/app/(app)/admin/sso/page.tsx`, linked from the
Admin navigation group as "Single sign-on") to list, create, edit, enable/disable and delete SSO
providers without calling the REST API by hand. The screen is built from
`components/admin/SsoProviderForm.tsx`, `components/admin/SsoProviderTable.tsx` and the typed
helpers in `frontend/lib/api/ssoAdmin.ts`, which build on the generated OpenAPI types.

- The route requires an admin role (`TENANT_ADMIN`, `SYSTEM_ADMIN`); any other role, or a session
  without a role cookie, renders the forbidden state with no create, edit, toggle or delete
  controls. The backend still enforces `USER_MANAGE` on every request.
- The form renders protocol-specific fields: OIDC takes the issuer, authorization, token, JWKS
  and optional end-session endpoints, client id and secret reference; SAML takes the SSO URL,
  entity id and certificate PEM. Switching protocol clears the other protocol's fields and the
  request body carries only the active protocol.
- Only an uppercase environment variable name is accepted for `clientSecretRef` (for example
  `IDP_CLIENT_SECRET`); the form never accepts or displays a raw client secret.
- The certificate PEM is validated in the browser (envelope, base64 body length and alphabet) and
  again by the backend, which parses the X.509 certificate.
- Choosing a default role other than `EMPLOYEE` shows a warning that every mapped user receives
  elevated permissions.
- Validation failures and conflicts from RFC 7807 responses keep the form values and show the
  server detail; the list refreshes after every mutation and a failed refresh keeps the last list
  with an inline retry.
- Deleting a provider requires confirmation in an `alertdialog` before the `DELETE` is sent.

## Frontend sign-out

`logout()` in `frontend/lib/auth.ts` posts to `/api/v1/auth/sso/logout` with the CSRF header and
credentials, parses `SsoLogoutResponse.redirectUrl` defensively (204, empty or malformed body
means an empty redirect) and clears the tenant, expiry and session cookies only after a
successful response.

- An absolute `https` `redirectUrl` without embedded credentials is followed with
  `window.location.assign`; `http`, `javascript`, `data`, `file`, protocol-relative, relative and
  credentialed values fall back to `/` (`safeLogoutRedirect`).
- HTTP failures throw `LogoutError` with the server detail and do not navigate; a network failure
  clears the local UI cookies, throws, and reports that the server session may still be active.
- Concurrent calls share one in-flight request, so a double click produces one request and one
  navigation.
- A password session receives an empty `redirectUrl` and lands on `/`. The full contract is in
  [`docs/session-lifecycle.md`](session-lifecycle.md).

## Security properties

- **OIDC**: state, nonce and PKCE (`S256`) are bound to a single authorization request; state is
  consumed with a conditional update so a callback cannot be replayed or raced. The ID token is
  verified with Nimbus JOSE (`JWKS` signature, issuer, expiry with clock skew, audience and nonce).
- **SAML**: XML parsing disables DTDs and external entities; exactly one Assertion is accepted; the
  Assertion or its Response must carry an XML signature whose single Reference points at that exact
  element id; duplicate XML ID attributes are rejected (signature wrapping); Issuer, Audience,
  Destination, Recipient, `InResponseTo`, `NotBefore`, `NotOnOrAfter` and
  `SubjectConfirmationData` are validated with a 120 s clock-skew allowance; assertion ids are
  inserted into a unique replay table.
- **JIT provisioning**: first federated sign-in creates the local user with an unusable password
  sentinel (`!sso-only`) so password login stays disabled; the `sso_identities` row links the
  subject. Existing accounts are matched by e-mail (case-insensitive) and linked.
- **RBAC mapping**: the configured `role_claim` (default `roles`) is inspected as a list; the first
  value matching `roleMappings` wins, otherwise `defaultRole` (default `EMPLOYEE`). The mapped role
  is applied on every sign-in.
- **Federated logout**: RP-initiated OIDC logout via `end_session_endpoint` with `client_id` and
  `post_logout_redirect_uri`; users without a provider end-session endpoint receive an empty URL and
  the local session is still revoked.
- **Cookie/CSRF**: SSO sessions use the same HttpOnly/Secure/SameSite cookies as password login.
  The SAML ACS is CSRF-exempt (browser POST from the IdP) but is authenticated by the signed
  assertion plus one-time RelayState.

## IdP test matrix

| Scenario | Expected result |
|---|---|
| Valid OIDC login with role claim mapped to `MANAGER` | Session issued, user provisioned/updated with `MANAGER` |
| OIDC callback with wrong/reused state or wrong nonce | `400` / `401`, no session |
| OIDC provider down or token endpoint non-2xx | `502 AWAP-IDN-0025`, no session |
| SAML valid signed assertion | Session issued, assertion id recorded |
| SAML invalid signature or tampered assertion | `401 AWAP-IDN-0023` |
| SAML replayed assertion id | `401 AWAP-IDN-0024` |
| SAML expired / not-yet-valid assertion outside 120 s skew | `401 AWAP-IDN-0023` |
| SAML wrong issuer, audience, destination, recipient or InResponseTo | `401 AWAP-IDN-0023` |
| Escalation target undefined | falls back to MANAGER, then TENANT_ADMIN (existing task escalation fallback) |
| Disabled provider in start or discovery | `404` / omitted from discovery |
| Logout with OIDC end-session endpoint | Local session revoked, cookies cleared, redirect URL returned |

## Tests

- `SsoProviderServiceTest`, `SsoRoleMapperTest`, `SsoStateServiceTest`, `SsoAccountServiceTest`
- `OidcTokenClientTest`, `OidcIdTokenVerifierTest`, `OidcSsoServiceTest`
- `SamlAssertionValidatorTest`, `SamlSsoServiceTest`, `SsoLoginServiceTest`
- `SsoAuthControllerTest`, `SsoProviderAdminControllerTest`, `SsoSessionIssuanceTest`

## Configuration

| Property | Env | Default |
|---|---|---|
| `awap.public-base-url` | `PUBLIC_BASE_URL` | `http://localhost:3000` |
| `awap.sso.sp-entity-id` | `SSO_SP_ENTITY_ID` | `awap-platform` |
| `awap.sso.clock-skew-seconds` | `SSO_CLOCK_SKEW_SECONDS` | `120` |

OIDC client secrets are named by `clientSecretRef` in each provider row and supplied through the
environment/Vault (for example `IDP_CLIENT_SECRET`).
