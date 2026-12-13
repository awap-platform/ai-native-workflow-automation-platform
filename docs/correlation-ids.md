# Correlation IDs

Issue #191 defines one correlation-ID contract across HTTP, Kafka, the outbox, the AI layer and
structured logs.

## Contract

| Hop | Field | Rules |
|---|---|---|
| HTTP request/response | `X-Correlation-Id` header | Accepted from the client; generated as a UUID when missing or unsafe. Max 64 chars, `[A-Za-z0-9._:-]`, must start with a letter or digit. The response always echoes the resolved value. |
| Logs | `correlationId` MDC key | Emitted by the structured JSON encoder on every line. PII is masked before the encoder sees the message and the MDC values. |
| Outbox | `outbox_events.correlation_id` | Captured in the same transaction as the business change. Legacy rows may be `NULL`; the relay then sends no header and the consumer generates one. |
| Kafka | `X-Correlation-Id` record header | Added by the relay; restored into the consumer MDC by `CorrelationIdRecordInterceptor` and cleared after the record, including the failure path. |
| AI layer | `X-Correlation-Id` request and response header | The backend forwards the current ID; the Python middleware validates/generates it, logs `correlationId` and echoes it. The actuator health indicator fails when the echo is missing or different. |

## Code map

- [`CorrelationId`](../backend/common/src/main/java/com/awap/common/correlation/CorrelationId.java)
- [`CorrelationIdFilter`](../backend/common/src/main/java/com/awap/common/correlation/CorrelationIdFilter.java)
- [`PiiMasker`](../backend/common/src/main/java/com/awap/common/logging/PiiMasker.java)
- [`PiiMaskingConsoleAppender`](../backend/common/src/main/java/com/awap/common/logging/PiiMaskingConsoleAppender.java)
- [`CorrelationIdKafkaHeaders`](../backend/identity/src/main/java/com/awap/engine/infrastructure/CorrelationIdKafkaHeaders.java)
- [`CorrelationIdRecordInterceptor`](../backend/identity/src/main/java/com/awap/engine/infrastructure/CorrelationIdRecordInterceptor.java)
- [`AiLayerClient`](../backend/identity/src/main/java/com/awap/ai/infrastructure/AiLayerClient.java)
- [`app/observability.py`](../ai-layer/app/observability.py)

## PII masking policy

Masked: email local parts, bearer tokens, JSON/key-value secrets (`password`, `token`, `secret`,
`authorization`, `api_key`), Turkish national IDs and long opaque tokens (kept as a deterministic
`sha256:<8 hex>` prefix for correlation).

Kept readable: trace IDs, correlation IDs, UUIDs, aggregate IDs and HTTP metadata. Masking happens
in the appender, so a future logging call site cannot bypass it accidentally.

## Frontend visibility (UI/UX phase 0)

- [`frontend/lib/api/client.ts`](../frontend/lib/api/client.ts) reads the echoed
  `X-Correlation-Id` header into `ApiError.correlationId`. `correlationIdOf()`
  is the single accessor used by UI code.
- **One builder per response.** `buildApiError(response, fallback)` attaches status, detail,
  correlation ID, `Retry-After` and field errors, and it reads the transport metadata *before* the
  body is consumed. `apiError(response, message)` serves the call sites that already know the
  user-facing copy (login enumeration, rate limits, stream setup). No path constructs an `ApiError`
  from a response without going through one of the two (issue #537).
- **The reader is defensive.** `Headers.get` is case-insensitive but joins repeated values with a
  comma, so the first usable token wins deterministically; control characters are stripped and the
  value is capped at `MAX_CORRELATION_ID_LENGTH` (128) because it is rendered in the DOM. A missing
  or blank header yields `undefined` — the UI never invents an ID.
- **The retry keeps the failing response's ID.** A 401 that refreshes and retries throws the
  `ApiError` of the retried response, so the ID belongs to the request that actually failed.
- [`frontend/components/ui/QueryState.tsx`](../frontend/components/ui/QueryState.tsx) and the work
  item action error (`components/tasks/TaskWorkItem.tsx`) render the ID under the message with
  `.awap-correlation` — including a rate-limited action, where the support handle matters most.
- `frontend/app/(app)/error.tsx` and
  [`frontend/app/global-error.tsx`](../frontend/app/global-error.tsx) fall back
  to the Next.js error digest when no API correlation ID exists.
- The Copilot answer panel already renders the AI-layer `correlation_id`.
- Tests: `frontend/lib/__tests__/apiCorrelation.test.ts`,
  `frontend/components/ui/__tests__/QueryState.test.tsx`,
  `frontend/components/tasks/__tests__/TaskWorkItem.test.tsx` and the browser assertions in
  `frontend/e2e/error-states.spec.ts`.

## Browser transport contract (issue #537)

The browser can only read a response header that it is allowed to read. Two deployment shapes
matter, and the SPA behaves identically in both:

| Shape | How the SPA reaches the API | What must be true |
|---|---|---|
| Compose / nginx / k8s ingress | Same origin (`/api/v1/...` reverse-proxied) | The proxy must pass `X-Correlation-Id` and `Retry-After` through unchanged; no CORS involvement. Any rewrite that strips them removes the support handle. |
| Local dev and the Playwright mocked run | Cross origin (`NEXT_PUBLIC_API_BASE=http://localhost:8080`) | The backend must list both headers in `Access-Control-Expose-Headers`, otherwise `fetch` hides them from JavaScript even though they are on the wire. |

The backend owns that exposure: `SecurityConfig.corsConfigurationSource` sets
`exposedHeaders = [X-Correlation-Id, Retry-After]` and allows `X-Correlation-Id` on requests
(`SecurityConfigCorsTest` pins both). Only these two are exposed — never the whole response.

A mocked Playwright route must mirror the real contract: put the header on the response *and*
list it in `access-control-expose-headers`. Do not set `access-control-allow-origin: *` on a
credentialed request — the browser then rejects the response entirely and the UI reports a network
error, which is exactly the false trail that hid this bug.

Diagnosing a missing ID: run the browser journey with the DevTools network panel, confirm the
header is on the response, then confirm it appears in `Access-Control-Expose-Headers` (cross-origin)
or in the proxy's response (same origin) before suspecting the client.

## Failure behaviour

- An unsafe or oversized client header is replaced and the request continues; the raw value is
  never logged.
- A missing Kafka header produces a generated ID rather than `null`.
- The MDC is cleared in `finally`/`afterRecord`/`failure`; a pooled thread never leaks an ID.
- An AI-layer probe that does not echo the ID makes the actuator health indicator `DOWN` when
  `awap.ai.layer.enabled=true`.
