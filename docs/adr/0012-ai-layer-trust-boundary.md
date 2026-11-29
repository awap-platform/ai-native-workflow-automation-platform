# ADR-0012: Close the AI layer to the backend trust boundary

- **Status:** Accepted
- **Date:** 2026-11-28
- **Issue:** #401
- **Related:** #283 (idempotency), #300 (routing metadata), `docs/ai-and-script-security.md`,
  `docs/secret-rotation.md`

## Context

Three weaknesses combined into a tenant-takeover primitive: the AI layer published port 8000 on the
host, the shared token defaulted to a known local value, and the AI layer only checked that token
when it was configured. `InternalAiToolAuth` then trusted plain `X-Tenant-Id`, `X-User-Id` and
`X-User-Role` headers after verifying only the shared secret; the forwarded user JWT was never
verified on that path. Anyone who could reach the AI layer or obtain the one secret could submit a
Copilot request with `X-User-Role: TENANT_ADMIN` and run state-changing tools in any tenant.

## Decision

1. **Network isolation.** The AI layer no longer publishes a host port in Compose (it is `expose`d
   only on the Compose network). Kubernetes adds a default-deny ingress policy plus an explicit
   `awap-backend → awap-ai-layer:8000` allowance. Nightly and E2E jobs reach the health endpoint
   through `docker compose exec`, not `localhost:8000`.
2. **Fail-closed configuration.** The AI layer refuses to start without
   `AI_LAYER_SERVICE_TOKEN` unless `AI_ALLOW_UNAUTHENTICATED=true` is explicitly set (tests/dev
   only). The HTTP dependency and the gRPC servicer both use `hmac.compare_digest` and reject a
   missing credential. `.env.example` ships an empty token and documents generation with
   `openssl rand -base64 48`.
3. **Cryptographic actor assertion.** The backend mints a short-lived token
   `v1.<exp>.<nonce>.<signature>` with HMAC-SHA256 over `tenant|user|role|exp|nonce`, signed with a
   separate `awap.ai.actor-secret`. The AI layer forwards the header unchanged and never mints one.
   `InternalAiToolAuth` verifies, in order: service token, actor signature, expiry (±5 s skew),
   nonce replay, and signed-context equality. Failures are 401/403 before any domain call.
4. **Message-shape hardening.** State-changing tools require `Idempotency-Key`; the AI layer
   generates one when the agent did not. The internal surface has a per-tenant tool-call budget and
   a `awap.ai.tool.calls{tenant,tool,outcome}` counter.
5. **Tool-error hygiene.** Upstream error text is sanitized (control characters stripped, 500
   characters capped) before it reaches the model or the SPA.

## Known limitations / follow-ups

- The nonce and rate-limit windows are in-process. A multi-replica deployment must move both to
  Redis. The single-instance fallback is recorded in `docs/ai-and-script-security.md`.
- The client-supplied `confirm_high_risk` flag is still accepted by the agent. The network and
  actor-token controls remove the tenant-takeover path; replacing the flag with a server-issued,
  single-use approval token remains a follow-up because it changes the agent's propose→confirm
  contract and the Phase 2 E2E journey.
- Kubernetes overlays must provide `awap/ai` Vault keys `service-token` and `actor-secret`; the
  ExternalSecret and workload references are committed and checked by `check-secret-keys.mjs`.

## Consequences

- A stolen service token alone cannot impersonate a tenant: the actor assertion is bound to the
  signed tenant/user/role and is single-use and short-lived.
- The AI layer is unreachable from the host, which also removes the unauthenticated local-dev
  surface.
- Existing internal callers must send a valid actor token; unit tests mint one through the same
  helper the backend uses.
