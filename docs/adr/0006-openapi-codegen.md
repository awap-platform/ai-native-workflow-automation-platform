# ADR-0006: OpenAPI-first contract, generated frontend types and conformance

- **Status:** Accepted
- **Date:** 2026-11-30
- **Issue:** #412 (supersedes the incremental client plan in #192)

## Context

The REST contract lives in [`docs/openapi/awap-openapi.yaml`](../openapi/awap-openapi.yaml).
`CLAUDE.md` requires API-first design, OpenAPI as the source of the code, mandatory
contract testing and no breaking changes. Before this decision the YAML was
hand-maintained, the only automated checks were Spectral lint and the controller
inventory, and the frontend hand-wrote every DTO and fetch call in
`frontend/lib/api.ts`. A backend field rename therefore produced a runtime
`undefined` instead of a compile error, and the spec itself was wrong about
tenant scope (`X-Tenant-Id`) and several response shapes.

## Decision

1. **The YAML document remains the single published contract.** Endpoint, DTO and
   spec changes land in the same pull request. The document now declares
   `bearerAuth` (JWT header) and `cookieAuth` (access/refresh cookies), documents
   `401`/`403`/`409`/`429` on every operation that can emit them, records
   `errors[]` (WP-29) and `x-awap-error-code` on `ProblemDetails`, and states that
   tenant scope is derived from the authenticated principal, never from a
   client-supplied header.
2. **The frontend types are generated, not hand-written.** `openapi-typescript`
   is a pinned dev dependency and `pnpm openapi:types` writes
   [`frontend/lib/generated/api.d.ts`](../../frontend/lib/generated/api.d.ts).
   The generated file is committed, carries the generator header and must never
   be edited by hand.
3. **A CI drift gate blocks stale output.** The `Frontend` job runs
   `pnpm openapi:types` and then `git diff --exit-code -- lib/generated`. A spec
   change without regenerated types fails CI (T13-N01).
4. **Typecheck stays on TypeScript 7.** TypeScript 7 ships the native compiler
   without the JavaScript factory API that AST-based generators require. The
   generator therefore runs against the repository's existing `typescript-6`
   compatibility alias through
   [`frontend/scripts/typescript-6-loader.mjs`](../../frontend/scripts/typescript-6-loader.mjs);
   `pnpm typecheck` continues to use TypeScript 7.0.2.
5. **`frontend/lib/api.ts` is a barrel over one module per domain.**
   [`frontend/lib/api/client.ts`](../../frontend/lib/api/client.ts) owns the base
   URL, credentials, CSRF bootstrap, error parsing, correlation ID and the
   single-flight refresh. Each domain (`auth`, `tasks`, `workflows`, `form`,
   `documents`, `notifications`, `analytics`, `admin`, `copilot`, plus `health`
   and `organization`) imports its DTOs from
   [`frontend/lib/api/types.ts`](../../frontend/lib/api/types.ts). Those aliases
   are derived from `components["schemas"]` and `operations[...]` in the
   generated document, so a removed or retyped property fails `tsc`
   (T13-N05). The fixture test
   `scripts/test/openapi-schema-mismatch.test.mjs` proves the failure mode, and
   `scripts/test/openapi-contract.test.mjs` exercises the rename/type-change
   cases of the breaking-change gate.
6. **Server responses are checked against the spec.** The
   `OpenApiResponseConformanceTest` MockMvc test validates real controller
   responses for auth, tasks and workflows with
   `com.atlassian.oai:swagger-request-validator-core`, including the 200 and
   `ProblemDetails` 401/403 shapes. The existing Pact consumer/provider flow is
   unchanged: Pact captures consumer expectations, OpenAPI checks the schema and
   this server-side test checks the implementation.
7. **Breaking changes remain a required PR gate.** The `API Lint` job is a
   required branch-protection check and runs
   [`scripts/openapi-breaking-change.mjs`](../../scripts/openapi-breaking-change.mjs)
   on every pull request against the base branch. Its suite fails on removed
   paths/methods/status codes, renamed response properties and changed property
   types (T13-N03/T13-N04).
8. **Deprecation stays on the released contract policy.** The two-release notice
   rule in [`docs/api-deprecation-policy.md`](../api-deprecation-policy.md) is
   unchanged; a deprecated operation is advertised with `Deprecation`/`Sunset`
   and the removal date is tracked by the same breaking-change review.

## Consequences

- A backend rename, removed field or retyped property now fails `pnpm typecheck`
  in the same pull request instead of surfacing as a runtime `undefined`.
- A spec edit without regenerated types fails the `Frontend` job.
- Breaking changes fail the required `API Lint` check before merge.
- Every PR renews the schema agreement for auth, tasks and workflows; the full
  controller surface remains covered by the controller inventory and Pact.
- Adding an endpoint requires a spec entry, regeneration and, for the covered
  domains, a conformance assertion. Additive changes (new paths, optional
  properties, new response codes) remain cheap.
- Server DTO code generation is still not adopted. Revisiting it requires a
  superseding ADR and a compatibility plan.
