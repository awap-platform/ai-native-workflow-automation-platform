# AI-Native Workflow Automation Platform (AWAP)

**Design, run and optimize business processes — visually, reliably and with AI.**

AWAP is a no-code workflow automation platform. Teams model business
processes once in a visual designer, and the platform takes care of the rest:
intelligent task routing, approvals, forms, deadlines, audit trails and agentic AI
assistance. It replaces manual, email-driven and spreadsheet-based processes with a
single, auditable system of record.

---

## What AWAP does

AWAP digitizes operational processes end to end:

| Capability | Description |
|---|---|
| **No-code workflow designer** | Drag-and-drop process modeling with `START`, `FORM`, `APPROVAL`, `TASK` and `END` nodes, draft/publish, versioning and rollback. |
| **Forms with validation** | Text, number, email, phone, date, boolean, select, multi-select and file fields with required/min-max/regex/server-side validation. |
| **Tasks & approvals** | Assign, claim, approve, reject, reassign and escalate tasks, with optimistic locking and double-approval protection. |
| **Organizational model** | Company → Department → Team → User hierarchy with position-based roles, mirrored automatically into workflow routing. |
| **Multi-tenancy** | Shared database with PostgreSQL row-level security; every request is tenant-scoped and isolated. |
| **Enterprise security** | JWT authentication with rotating refresh tokens, RBAC permissions, CSRF protection, HttpOnly cookies, rate limiting, ClamAV file scanning and Vault-backed secrets. |
| **Event-driven engine** | Transactional outbox to Kafka with DLQ and retry, so workflow events are delivered reliably and in order. |
| **AI Copilot service** | A FastAPI/gRPC Copilot with a LangGraph agent graph, versioned prompts, permission-checked tools, HITL, latency metrics and an async job path. LangChain is intentionally not installed (see ADR-0009). |
| **Observability** | Prometheus metrics, OpenTelemetry tracing, structured JSON logs with correlation IDs, and Grafana dashboards. |

---

## Architecture

AWAP is a modular monorepo with three runtime layers connected by a REST API and an
event bus.

```mermaid
flowchart LR
    UI[Frontend<br/>Next.js + TypeScript] -->|REST /api/v1| API[Backend<br/>Java 25 + Spring Boot]
    API --> PG[(PostgreSQL<br/>RLS multi-tenancy)]
    API --> K[Kafka<br/>outbox + DLQ]
    API --> AI[AI Layer<br/>Python + FastAPI]
    API --> MINIO[(MinIO<br/>object storage)]
    API --> REDIS[(Redis<br/>rate limiting)]
    subgraph OBS[Observability]
        PROM[Prometheus] --> GRAF[Grafana]
        API --> OTLP[OTel Collector]
    end
```

| Layer | Responsibility | Stack |
|---|---|---|
| `backend/` | Identity, organization, workflow definitions, engine, tasks, forms, files | Java 25, Spring Boot 4.1.3, Maven |
| `frontend/` | Workflow designer, form builder, task/approval screens, admin | Next.js 16, TypeScript 7.0.2, TanStack Query, React Flow, Tailwind |
| `ai-layer/` | Copilot API, gRPC transport, prompt/tool orchestration | Python 3.15.x, FastAPI, pinned LangGraph |
| `infra/` | Local stack, Kubernetes manifests, observability | Docker Compose, Kafka + Schema Registry, PostgreSQL, MinIO, OpenSearch, Vault, Prometheus, Grafana |

The authoritative compatibility matrix is maintained in
[`COMPATIBILITY.md`](COMPATIBILITY.md).

---

## Repository layout

```
.
├── backend/       # Java 25 + Spring Boot 4.1.3 (Maven multi-module: common, identity)
├── frontend/      # Next.js 16 + TypeScript (pnpm)
├── ai-layer/      # Python + FastAPI (health/readiness contract today)
├── infra/         # Docker Compose, Kubernetes manifests, observability
├── docs/          # intent, spec, Architecture Decision Records
├── .github/       # CI/CD workflows, PR template, Dependabot
└── COMPATIBILITY.md
```

---

## Getting started

### Prerequisites

- Docker + Docker Compose (recommended; no local JDK/Node/Python needed)
- For local development only: JDK 25 (Temurin), Node.js 26 LTS + pnpm, Python 3.15 (uv)

### Quick start (one command)

```bash
cp infra/.env.example infra/.env   # optional; local defaults are safe
make up
```

`make up` runs the `full` Compose profile, which starts **every** runtime
dependency and application: PostgreSQL, Redis, Kafka + Schema Registry, MinIO,
ClamAV, OpenSearch, Vault, Prometheus, Grafana, the OpenTelemetry collector, the
fake webhook used by the E2E suite, the backend, the frontend and the AI layer.
MinIO, ClamAV and the AI layer are enabled by this profile, and the backend
enables Kafka, MinIO, ClamAV, OpenSearch and AI integrations. The command then:

1. fails early on a host-port conflict;
2. waits for every healthcheck with bounded retries and a named error;
3. runs idempotent provisioning for buckets (`minio-init`), Kafka topics
   (`kafka-init`) and the Debezium outbox connector (`debezium-init`);
4. seeds the local tenant and verifies login.

`make up` streams the Compose build output and prints a stage-based progress bar,
so the current phase is visible:

```text
[#-------------------]   5% Port preflight - no conflicts
[#####---------------]  25% Build and start containers - docker compose up --build --wait
[###########---------]  57% Wait for services - backend (1/7)
[################----]  78% Provision Kafka, MinIO and Debezium - kafka-init (1/3)
[####################] 100% stack ready: http://localhost:3000
```

The one-shot provisioners (`kafka-init`, `minio-init`, `debezium-init`) are
excluded from the Compose `--wait` phase and run in the provisioning stage,
because Compose treats any exited container, including exit code 0, as a failed
service.

| Target | What it does |
|---|---|
| `make up` | Start the full stack, wait, provision and seed. |
| `make up-minimal` | Start only PostgreSQL, Redis, Kafka, Schema Registry, backend and frontend. |
| `make down` | Stop the full stack; volumes are kept. |
| `make reset` | Remove volumes (stale-state recovery) and start a clean seeded stack. |
| `make seed` | Idempotently create the local tenant and verify login. |
| `make provision` | Idempotently create buckets, Kafka topics and the Debezium connector. |
| `make logs` / `make ps` / `make config` | Inspect the running stack. |

| Service | URL |
|---|---|
| Frontend | http://localhost:3000 |
| Backend (REST + actuator) | http://localhost:8080 |
| AI layer | http://localhost:8000/api/v1/health |
| Fake webhook (E2E control/requests) | http://localhost:9099 |
| MinIO (API / console) | http://localhost:9000 / http://localhost:9001 |
| Grafana | http://localhost:3001 |
| Prometheus | http://localhost:9090 |
| Schema Registry | http://localhost:8081 |
| Debezium Connect | http://localhost:8083 |

Limitations and resource requirements:

- The full profile needs roughly **8 GB of free RAM** and 10 GB of disk. Use
  `make up-minimal` on smaller laptops.
- The first run downloads ClamAV signatures and builds three images, so it takes
  several minutes. Later starts reuse the cached layers and volumes.
- All credentials in `infra/.env.example` are local-only placeholders. Never
  commit a real secret; production uses Vault/External Secrets.
- The full profile pulls the Bitnami legacy MinIO image
  (`bitnamilegacy/minio`), because MinIO's upstream `quay.io` images now require
  authentication. Override `MINIO_IMAGE`/`MINIO_CLIENT_IMAGE` if you mirror a
  different MinIO build.
- Flyway applies database migrations automatically inside the backend container.
  The backend receives `FLYWAY_USER`/`FLYWAY_PASSWORD` from the same
  `POSTGRES_USER`/`POSTGRES_PASSWORD` values, so copying `infra/.env.example` is
  safe. Changing those credentials after the first start still requires
  `make reset`, because the PostgreSQL volume keeps the original password.

Direct Compose use is still supported:

```bash
docker compose -f infra/docker-compose.yml --profile full up -d --build
docker compose -f infra/docker-compose.yml --profile full down -v
```

### Local development (manual)

Run only the databases and brokers in Docker, and each application layer outside
Docker when iterating on code:

```bash
# 1. Databases / brokers
cd infra
docker compose up -d postgres redis kafka schema-registry

# 2. Backend
cd ../backend
./mvnw verify
DB_URL=jdbc:postgresql://localhost:5432/awap DB_USER=awap DB_PASSWORD=awap \
  ./mvnw -pl identity spring-boot:run

# 3. Frontend
cd ../frontend
pnpm install
pnpm dev

# 4. AI layer
cd ../ai-layer
uv sync --locked
uv run uvicorn app.main:app --reload
```

---

## AI layer capabilities

The AI layer is intentionally small today. The table below is the single capability truth:

- `Status` is one of `Implemented`, `Partial` or `Not implemented` — nothing else.
- `Implementation` links to the code that provides the capability.
- `Proof` links to the test, eval, fixture or contract that proves it.

`scripts/check-docs-drift.mjs` fails in CI when a row has an unknown status, a dead link, or
fewer than two links. The versioned contract is
[`docs/openapi/ai-layer-openapi.yaml`](docs/openapi/ai-layer-openapi.yaml).

| Capability | Status | Implementation | Proof |
|---|---|---|---|
| `GET /api/v1/health` (liveness + version/build metadata) | Implemented | [`HealthController`](backend/identity/src/main/java/com/awap/identity/api/HealthController.java) | [`awap-openapi.yaml`](docs/openapi/awap-openapi.yaml) |
| `GET /api/v1/health/live` | Implemented | [`HealthController`](backend/identity/src/main/java/com/awap/identity/api/HealthController.java) | [`observability-dod.md`](docs/observability-dod.md) |
| `GET /api/v1/health/ready` (503 when a configured dependency is down) | Implemented | [`HealthController`](backend/identity/src/main/java/com/awap/identity/api/HealthController.java) | [`observability-dod.md`](docs/observability-dod.md) |
| LangGraph agent graph on Python 3.15 (no LangChain meta-package) | Implemented | [`agent.py`](ai-layer/app/copilot/agent.py) | [`test_copilot_agent.py`](ai-layer/tests/test_copilot_agent.py) |
| Copilot chat, workflow discovery/initiation, task query/completion, approval assistance | Implemented | [`runner.py`](ai-layer/app/copilot/runner.py) | [`phase-9-ai-copilot.spec.ts`](frontend/e2e/phase-9-ai-copilot.spec.ts) |
| Permission-checked backend tools + HITL + audit | Implemented | [`tools.py`](ai-layer/app/copilot/tools.py) | [`test_copilot_tools.py`](ai-layer/tests/test_copilot_tools.py) |
| Versioned prompts and dynamic model routing | Implemented | [`prompts.py`](ai-layer/app/copilot/prompts.py) | [`check-prompt-versions.mjs`](scripts/check-prompt-versions.mjs) |
| Tenant-scoped knowledge search with chunking | Implemented | [`KnowledgeSearchService`](backend/common/src/main/java/com/awap/common/knowledge/KnowledgeSearchService.java) | [`KnowledgeSecurityMutationTest`](backend/common/src/test/java/com/awap/common/knowledge/KnowledgeSecurityMutationTest.java) |
| Lexical + hashed hybrid retrieval with optional learned embedding provider | Implemented | [`HttpEmbeddingVectorizer`](backend/common/src/main/java/com/awap/common/knowledge/HttpEmbeddingVectorizer.java) | [`HttpEmbeddingVectorizerTest`](backend/common/src/test/java/com/awap/common/knowledge/HttpEmbeddingVectorizerTest.java) |

The backend calls the AI layer through the authenticated `/api/v1/copilot/*` proxy when
`AI_COPILOT_ENABLED=true`. See [`docs/ai-copilot.md`](docs/ai-copilot.md),
[`ai-layer/README.md`](ai-layer/README.md) and
[`ai-layer/COMPATIBILITY.md`](ai-layer/COMPATIBILITY.md).

---

## Quality gates

Every pull request passes automated checks: build and tests, ArchUnit/Checkstyle/
ESLint/Ruff static analysis, OWASP and Trivy vulnerability scans, Pact contract
tests, coverage gates and SBOM generation.

---

## Documentation

- [`docs/intent.md`](docs/intent.md) — product intent and goals
- [`docs/spec.md`](docs/spec.md) — technical specification
- [`docs/ai-copilot.md`](docs/ai-copilot.md) — Phase 2 Copilot, tools, HITL and routing
- [`docs/adr/`](docs/adr/) — Architecture Decision Records
- [`docs/openapi/ai-layer-openapi.yaml`](docs/openapi/ai-layer-openapi.yaml) — versioned AI layer contract
- [`docs/correlation-ids.md`](docs/correlation-ids.md) — correlation-ID contract and PII masking
- [`docs/role-model.md`](docs/role-model.md) — role hierarchy and position-based assignment
- [`docs/form-file-submission.md`](docs/form-file-submission.md) — FILE field / scanned document contract
- [`docs/coverage-ratchet.md`](docs/coverage-ratchet.md) — coverage ratchet, changed-line gate and trend
- [`docs/break-glass-log.md`](docs/break-glass-log.md) — audited single-maintainer break-glass record
- [`docs/sbom.md`](docs/sbom.md) — per-layer SBOMs, merge, signing and verification
- [`docs/accessibility.md`](docs/accessibility.md) — accessibility coverage matrix
- [`docs/csp.md`](docs/csp.md) — Content Security Policy
- [`docs/backend-verification.md`](docs/backend-verification.md): local full backend verification record and commands
- [`docs/frontend-verification.md`](docs/frontend-verification.md): local frontend quality gate verification record
- [`docs/ai-layer-verification.md`](docs/ai-layer-verification.md): local AI layer test and dependency verification record
- [`CONTRIBUTING.md`](CONTRIBUTING.md): setup, branch naming, commit, test and pull request rules
- [`SECURITY.md`](SECURITY.md): supported versions, private vulnerability reporting, scope and safe harbor
- [`CODEOWNERS`](CODEOWNERS): review ownership for backend, frontend, AI, infra and security paths
- [`CLAUDE.md`](CLAUDE.md) — project constitution (binding rules)

## License

[MIT](LICENSE)
