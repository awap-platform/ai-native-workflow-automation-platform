#!/usr/bin/env bash
# Issue #407: the JRE image intentionally installs no curl/wget, so the healthcheck uses bash's
# /dev/tcp. It probes the process-only liveness endpoint: a database/Redis/Kafka outage must fail
# readiness, never the container healthcheck (which Kubernetes would turn into a restart).
set -eu

port="${PORT:-8080}"

if ! exec 3<>"/dev/tcp/127.0.0.1/${port}" 2>/dev/null; then
  echo "healthcheck: cannot connect to 127.0.0.1:${port}" >&2
  exit 1
fi

printf 'GET /actuator/health/liveness HTTP/1.0\r\nHost: localhost\r\n\r\n' >&3
response="$(cat <&3 || true)"

if ! printf '%s' "${response}" | grep -q '^HTTP/1\.[01] 200'; then
  echo "healthcheck: liveness returned a non-200 response" >&2
  exit 1
fi

printf '%s' "${response}" | grep -q '"status":"UP"' || {
  echo "healthcheck: liveness status is not UP" >&2
  exit 1
}
