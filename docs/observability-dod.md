# Observability Definition of Done

Verification steps for the observability spine: a real application metric must be emitted to
Prometheus and visible in Grafana, and a real trace must flow through the OpenTelemetry collector
with its trace ID visible in structured JSON logs.

## Metric

- `TaskService` increments the `awap.task.decisions` counter (label `decision`) on approve/reject.
- `GET /actuator/prometheus` exposes the metric (protected by the actuator security rules).
- Prometheus scrapes `backend:8080/actuator/prometheus` via `infra/prometheus/prometheus.yml`.
- Grafana provisions the `AWAP Overview` dashboard from
  `infra/grafana/provisioning/dashboards/awap.json`.

## Trace

- The backend exports spans to the OTel collector configured in
  `infra/otel-collector/otel-collector-config.yml`.
- Micrometer tracing propagates the trace ID into structured JSON logs
  (`backend/identity/src/main/resources/logback-spring.xml`).

## Verification checklist

The live proof is automated in
[`infra/observability/prove-observability.mjs`](../infra/observability/prove-observability.mjs)
and runs in the `Observability Proof` CI job on every pull request. Evidence is uploaded as the
`observability-evidence` artifact.

- [x] A task approve/reject increases `awap_task_decisions_total` in `/actuator/prometheus`.
- [x] Prometheus targets report the backend as UP.
- [x] Grafana renders the dashboard and the query returns data.
- [x] A request produces a span in the OTel collector (span count increases).
- [x] The JSON log line for that request carries the same trace ID as the span.

## Production scrape decision (issue #409)

`/actuator/prometheus` was exposed only when `awap.metrics.public=true`, which prod left at
`false`; every production dashboard and alert therefore had no application data.

**Decision: option B — network-scoped public endpoint.** The prod profile sets
`awap.metrics.public=true`, and the endpoint is reachable only from the monitoring namespace
(NetworkPolicy `awap-backend-ingress` allows `monitoring` on port 8080). The ingress has no
`/actuator/**` route, so the endpoint is not internet-reachable. A dedicated bearer-token principal
(option A) was rejected because it adds a second machine credential and a Prometheus secret mount
for no additional isolation over the NetworkPolicy.

- `infra/k8s/overlays/prod/prometheus.prod.yml` is rendered as the `awap-prometheus-config`
  ConfigMap by the prod overlay and scrapes `job="awap-backend"`, `job="awap-ai-layer"` (`/metrics`)
  and `job="awap-frontend-rum"`.
- `AwapMetricsTargetMissing` (`absent_over_time(up{job="awap-backend"}[5m])`) covers the case where
  the target disappears entirely, which `up == 0` cannot see.
- Backend integration tests assert 200 with the public metrics flag and 401 without it (even with a
  user JWT). The overlay validator rejects any ingress path starting with `/actuator`.
- Grafana backend panels pin `job="awap-backend"`; the dashboard test fails when the filter is
  missing.

Each check fails with the missing metric, target, dashboard or trace ID; a collector outage fails
the job instead of being skipped. Local run:

```bash
make up
node infra/observability/prove-observability.mjs
```

## Audit console endpoints are not actuator endpoints (issue #534)

The platform-scope audit trail is served by `GET /api/v1/admin/audit?scope=PLATFORM` and its CSV
export, under the existing `USER_MANAGE` authority. It adds nothing to `/actuator/*`, so the matrix
below — and the assertions of the deployed-profile test (`/actuator/env`, `/actuator/beans`,
`/actuator/heapdump` and friends are absent, `/actuator/health`, `/actuator/info`,
`/actuator/prometheus` behave as listed) — is unchanged. The retention job publishes
`awap.audit.retention.purged{scope="PLATFORM"}`, which is visible on `/actuator/prometheus` like every
other counter.

## Actuator and log-level matrix per profile (issue #427)

`ActuatorProfileMatrixTest` reads the shipped YAML files and asserts this matrix, so a profile can no
longer drift behind review:

| Setting | dev (local stack) | staging | prod |
| --- | --- | --- | --- |
| `management.endpoints.web.exposure.include` | `health,info,prometheus,httpexchanges` | `health,info,prometheus` | `health,info,prometheus` |
| `management.endpoint.health.show-details` | `${HEALTH_SHOW_DETAILS:never}` (compose sets `always`) | `never` | `never` |
| `management.endpoint.health.show-components` | inherited | `never` | `never` |
| `awap.metrics.public` | `true` in compose | `false` | `false` |
| `logging.level.com.awap` | `DEBUG` | `INFO` | `INFO` |

`httpexchanges`, `env`, `beans`, `configprops`, `heapdump` and `threaddump` must not appear in a
deployed profile (`noDeployedProfileExposesADetailRichEndpoint`). Liveness stays a process check
(`ping`); readiness owns `db,redis,kafka,outboxRelay,aiLayer`, and `validate-group-membership: false`
keeps startup working when an optional integration is absent.

Because that flag also hides a **typo**, the group is verified from both ends (issue 527):

- `ReadinessGroupReporter` resolves every configured name against the live
  `HealthContributorRegistry` at startup and logs one line: `Readiness health group resolved N of M
  contributor(s): [...]; unresolved (optional integration disabled or misspelled): [...]`.
- `ReadinessGroupITest` asserts the shipped YAML list is exactly the documented one and that every
  name resolves or belongs to the documented optional set (`redis`, `kafka` and `aiLayer` when the
  profile has them off). A renamed contributor fails the build instead of disappearing from readiness.
- `ReadinessGroupDegradationITest` pins the documented subset: with Kafka and Redis disabled,
  readiness still checks `db` and `outboxRelay`, and the three absences are named.

Expected membership per profile:

| Contributor | dev (compose) | staging | prod | Absent when |
| --- | --- | --- | --- | --- |
| `db` | required | required | required | never (startup fails first) |
| `redis` | required | required | required | `management.health.redis.enabled=false` |
| `kafka` | required | required | required | `management.health.kafka.enabled=false` |
| `outboxRelay` | required | required | required | never |
| `aiLayer` | required (compose enables the AI layer) | optional | optional | `awap.ai.layer.enabled` is not `true` |

Changing a row means changing the test and this table in the same PR.

The matrix is also proven over HTTP, not only in YAML (issue 528). `ActuatorExposureITest` boots the
application with the shipped prod values, authenticates as an operator and requires the discovery
index at `/actuator` to be exactly `self, health, health-path, info, prometheus`, while
`/actuator/env`, `/actuator/httpexchanges`, `/actuator/beans`, `/actuator/configprops`,
`/actuator/threaddump` and `/actuator/heapdump` are not served and leak neither `java.home` nor
`systemProperties`; `/actuator/prometheus` stays 401/403 even with a user token.
`ActuatorExposureControlITest` deliberately exposes `env` and requires it to answer `200` and to
appear in the index, so the prod assertions cannot pass because the actuator is broken. Both run in
the `Actuator Exposure` workflow on PRs that touch the actuator config or the security chain.

## Observability re-validation (issue 741, 2027-01-02)

Re-run on main at `396a9cb` with the full local Compose stack:

- `node infra/observability/validate-slo-catalogue.mjs`: 9 SLOs and 76 alert map entries validated.
- `node infra/prometheus/validate-live-queries.mjs`: 44/44 checks passed, including every sentinel
  empty-result expectation.
- `promtool check rules`: `alert-rules.yml` 81 rules, `cdc-alert-rules.yml` 3,
  `rum-alert-rules.yml` 6, `auth-session.rules.yml` 3, `tenant-signup.rules.yml` 4.
- `promtool test rules`: the alert-rules suite now covers all 81 declared rules, the CDC suite adds
  the duplicate-rate alert and the new RUM suite covers all six web-vitals alerts.
- `node --test infra/prometheus/test/*.test.mjs infra/grafana/test/*.test.mjs
  infra/observability/test/*.test.mjs`: 81 passed, including the rule test coverage guard and its
  uncovered-rule negative fixture.
- `node infra/observability/prove-observability.mjs` against `docker compose --profile full`
  produced trace `a39499374cdf1cd5ae723ade35022e55`, the `awap_task_decisions_total` series, an UP
  `backend:8080` target, one Grafana dashboard frame, the OTLP span and a JSON log line carrying the
  same trace ID. The generated evidence directory was removed after the run.
