# Compatibility Matrix

This matrix records the fixed versions and the results of the pilot
compatibility verification performed before development started. It is updated
on every version change (see `CLAUDE.md` — Version Compatibility Rules).

## Fixed Versions

| Component | Fixed Version | Verified | Notes |
|---|---|---|---|
| Java | 25 (LTS, Temurin) | ✅ | `mvn verify` BUILD SUCCESS with Spring Boot 4.1.1 |
| Spring Boot | 4.1.1 | ✅ | Parent BOM; `--release 25` compile |
| Maven | 3.9.x | ✅ | 3.9.9 used for the pilot test; Maven Wrapper committed |
| TypeScript | 7.0.2 | ✅ | Native compiler; `typecheck`/`build` on TS 7, `lint` via TS 6 API |
| Next.js | 16.4.x | ✅ | `next build` (Turbopack) OK |
| React | 19.3.x | ✅ | |
| Node.js | 24 LTS | ✅ | |
| pnpm | 12.x | ✅ | |
| Python | 3.15.x (uv) | ✅ | uv-managed with committed `uv.lock`; patch pin in `ai-layer/.python-version`; cp315 wheels verified |
| FastAPI | 0.135.x | ✅ | installed via `uv` from PyPI |
| LangChain | 1.4.x | ✅ | installed via `uv` from PyPI |
| LangGraph | 1.2.x | ✅ | installed via `uv` from PyPI |

## AI Layer Notes

- The AI Layer environment is managed **with uv**; `ai-layer/pyproject.toml`
  and the committed `ai-layer/uv.lock` are the single source of truth.
- Python stays on the 3.15 line (`requires-python = ">=3.15.0,<3.16"`); the
  patch release is pinned in `ai-layer/.python-version`. C-based dependencies
  (`numpy`, `orjson`, `pydantic-core`) are verified by the pilot compatibility
  check (`ai-layer/compat_check.py`).
- `langchain` (1.4.x) and `langgraph` (1.2.x) are installed from PyPI.
- `environment.yml` was removed; the AI layer no longer depends on conda.

## Frontend Notes

- TypeScript 7.0.2 (native compiler) is pinned in `frontend/package.json`.
- `tsconfig.json` enables `strict`, `noUncheckedIndexedAccess` and
  `exactOptionalPropertyTypes`.
- `pnpm typecheck` (`next typegen && tsc --noEmit`) and `pnpm build` run on
  TypeScript 7.0.2.
- `pnpm lint` runs ESLint via `scripts/lint.mjs`, which redirects
  typescript-eslint to the `typescript-6` alias (TypeScript 6 API) until
  typescript-eslint ships TS 7 support (typescript-eslint#10940).

## Version Upgrade Policy

- Upgrades are performed only through Renovate / Dependabot after CI passes.
- On every upgrade: OWASP Dependency Scan, `mvn verify`,
  `pnpm build && pnpm typecheck && pnpm lint`, `ruff check`, and
  `uv sync --locked` must pass.
- A PR containing an incompatible version is automatically rejected in CI.

## Jackson BOM security override

`backend/pom.xml` pins `jackson-2-bom.version` to 2.21.7 and `jackson-bom.version` to 3.1.7 to
close CVE-2026-89407, CVE-2026-89425, CVE-2026-68497, CVE-2026-91776 and CVE-2026-91777 (Spring
Boot 4.1.1 manages lower versions).

- Removal condition: Spring Boot's own BOM manages at least 2.21.7 (Jackson 2) and 3.1.7
  (Jackson 3).
- Enforcement: `backend/scripts/check-jackson-versions.sh` runs in CI and fails below the floor.
- Compatibility: `JacksonCompatibilityTest` covers UUID/Instant round-trips, unknown fields,
  strict mode and the Avro payload shape.
- Regression signal: the `Vulnerability Scan` CI job publishes a severity breakdown/annotations
  and escalates repeated `main` failures; a gated Jackson finding points back to this floor. See
  runbook O21 (`docs/operations-runbook.md#o21--trivy-regression-signal-issue-162`).
- Decision record and removal checklist: `docs/adr/0005-jackson-bom-override.md`.
