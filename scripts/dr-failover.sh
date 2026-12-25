#!/usr/bin/env sh
#
# Cross-region failover procedure for the DR overlay (issue 645).
#
# Steps with RTO checkpoints:
#   1. fence the failed region write path (RTO <= 5 minutes)
#   2. verify the DR secrets exist in the DR namespace (RTO <= 15 minutes)
#   3. restore or promote PostgreSQL through the restore drill (RTO <= 120 minutes)
#   4. start services from the DR overlay (RTO <= 130 minutes)
#   5. validate readiness through the DR host before switching traffic (RTO <= 150 minutes)
#   6. switch DNS or ingress to the DR cluster (RTO <= 165 minutes)
#   7. record the timeline and measured RTO/RPO (RTO <= 240 minutes)
#
# Usage:
#   scripts/dr-failover.sh --fence-confirmed [--dry-run] [--failed-namespace awap-prod]
#                          [--dr-namespace awap-dr] [--dr-host dr.awap.example.com]
#                          [--db-url JDBC_URL]
#
# Environment:
#   FENCE_CONFIRMED=yes      alternative to --fence-confirmed
#   DR_DB_URL                restored DR database JDBC URL (required outside --dry-run)
#   KUBECTL_CMD              kubectl binary override (tests)
#   CURL_CMD                 curl binary override (tests)
#   RESTORE_CMD              restore command override (default scripts/restore-drill.sh)
#   DNS_SWITCH_CMD           optional command that performs the DNS cutover
#   DR_READY_ATTEMPTS        readiness attempts (default 30)
#   DR_READY_DELAY           seconds between readiness attempts (default 2)
set -eu

DRY_RUN=0
FENCE_CONFIRMED="${FENCE_CONFIRMED:-no}"
FAILED_NAMESPACE="awap-prod"
DR_NAMESPACE="awap-dr"
DR_HOST="dr.awap.example.com"
DR_DB_URL="${DR_DB_URL:-}"
KUBECTL_CMD="${KUBECTL_CMD:-kubectl}"
CURL_CMD="${CURL_CMD:-curl}"
RESTORE_CMD="${RESTORE_CMD:-scripts/restore-drill.sh}"
DNS_SWITCH_CMD="${DNS_SWITCH_CMD:-}"
READY_ATTEMPTS="${DR_READY_ATTEMPTS:-30}"
READY_DELAY="${DR_READY_DELAY:-2}"

usage() {
  if [ -n "${1:-}" ]; then echo "dr-failover: ERROR $1" >&2; fi
  echo "usage: $0 --fence-confirmed [--dry-run] [--failed-namespace NS] [--dr-namespace NS] [--dr-host HOST] [--db-url JDBC_URL]" >&2
  exit 2
}

while [ "$#" -gt 0 ]; do
  case "$1" in
    --dry-run) DRY_RUN=1; shift ;;
    --fence-confirmed) FENCE_CONFIRMED=yes; shift ;;
    --failed-namespace) [ "$#" -ge 2 ] || usage "missing value for --failed-namespace"; FAILED_NAMESPACE="$2"; shift 2 ;;
    --dr-namespace) [ "$#" -ge 2 ] || usage "missing value for --dr-namespace"; DR_NAMESPACE="$2"; shift 2 ;;
    --dr-host) [ "$#" -ge 2 ] || usage "missing value for --dr-host"; DR_HOST="$2"; shift 2 ;;
    --db-url) [ "$#" -ge 2 ] || usage "missing value for --db-url"; DR_DB_URL="$2"; shift 2 ;;
    -h|--help) usage ;;
    *) usage "unknown option: $1" ;;
  esac
done

fail() {
  echo "dr-failover: ERROR $1" >&2
  exit 1
}

step() {
  checkpoint="$1"
  name="$2"
  shift 2
  if [ "$DRY_RUN" -eq 1 ]; then
    echo "dr-failover: [$checkpoint] $name: DRY-RUN $*"
  else
    echo "dr-failover: [$checkpoint] $name"
  fi
}

run_or_print() {
  if [ "$DRY_RUN" -eq 1 ]; then
    echo "dr-failover: command: $*"
    return 0
  fi
  "$@"
}

# Step 1: fence the failed region before any restore or DNS action to avoid split-brain writes.
if [ "$FENCE_CONFIRMED" != "yes" ]; then
  fail "fence step not acknowledged; stop and confirm writes are fenced in ${FAILED_NAMESPACE} before rerunning with --fence-confirmed"
fi
step "RTO <= 5m" "fence" "scale backend and ai-layer deployment to zero in ${FAILED_NAMESPACE}"
if [ "$DRY_RUN" -eq 1 ]; then
  echo "dr-failover: command: ${KUBECTL_CMD} -n ${FAILED_NAMESPACE} scale deployment/awap-backend deployment/awap-ai-layer --replicas=0"
else
  "${KUBECTL_CMD}" -n "$FAILED_NAMESPACE" scale deployment/awap-backend deployment/awap-ai-layer --replicas=0 >/dev/null ||
    fail "fence step failed: could not scale down write path in ${FAILED_NAMESPACE}"
  echo "dr-failover: fenced ${FAILED_NAMESPACE} write path (confirm the failed region is read-only or isolated)"
fi

# Step 2: verify the DR secrets exist before touching the database or services.
step "RTO <= 15m" "dr-secrets" "verify awap-dr-secrets and awap-backups-secret-key in ${DR_NAMESPACE}"
if [ "$DRY_RUN" -eq 1 ]; then
  echo "dr-failover: command: ${KUBECTL_CMD} -n ${DR_NAMESPACE} get secret awap-dr-secrets awap-backups-secret-key"
else
  "${KUBECTL_CMD}" -n "$DR_NAMESPACE" get secret awap-dr-secrets awap-backups-secret-key >/dev/null 2>&1 ||
    fail "missing DR secret awap-dr-secrets or awap-backups-secret-key in namespace ${DR_NAMESPACE}"
fi

# Step 3: restore or promote the database and run Flyway validation through the restore drill.
if [ -z "$DR_DB_URL" ]; then
  if [ "$DRY_RUN" -eq 1 ]; then
    DR_DB_URL="jdbc:postgresql://dr-postgres.${DR_NAMESPACE}.svc:5432/awap"
    echo "dr-failover: using documented DR database target ${DR_DB_URL}"
  else
    fail "DR database URL is required; pass --db-url or set DR_DB_URL"
  fi
fi
step "RTO <= 120m" "database-restore" "restore and validate ${DR_DB_URL} with ${RESTORE_CMD}"
if [ "$DRY_RUN" -eq 1 ]; then
  echo "dr-failover: command: ${RESTORE_CMD} --db-url ${DR_DB_URL}"
else
  set +e
  RESTORE_OUTPUT=$("$RESTORE_CMD" --db-url "$DR_DB_URL" 2>&1)
  RESTORE_STATUS=$?
  set -e
  if [ "$RESTORE_STATUS" -ne 0 ]; then
    printf '%s\n' "$RESTORE_OUTPUT" >&2
    fail "step database-restore failed (Flyway validation or pg_restore exit ${RESTORE_STATUS})"
  fi
  printf '%s\n' "$RESTORE_OUTPUT"
fi

# Step 4: start services against the DR endpoints from the versioned overlay.
step "RTO <= 130m" "services-start" "apply infra/k8s/overlays/dr in namespace ${DR_NAMESPACE}"
if [ "$DRY_RUN" -eq 1 ]; then
  echo "dr-failover: command: ${KUBECTL_CMD} apply -k infra/k8s/overlays/dr"
else
  "${KUBECTL_CMD}" apply -k infra/k8s/overlays/dr >/dev/null ||
    fail "step services-start failed: could not apply the DR overlay"
fi

# Step 5: prove readiness after restore before switching DNS or ingress.
step "RTO <= 150m" "readiness" "poll https://${DR_HOST}/actuator/health/readiness"
if [ "$DRY_RUN" -eq 1 ]; then
  echo "dr-failover: command: ${CURL_CMD} -fsS https://${DR_HOST}/actuator/health/readiness (up to ${READY_ATTEMPTS} attempts)"
else
  READY=0
  ATTEMPT=0
  while [ "$ATTEMPT" -lt "$READY_ATTEMPTS" ]; do
    ATTEMPT=$((ATTEMPT + 1))
    if "${CURL_CMD}" -fsS "https://${DR_HOST}/actuator/health/readiness" >/dev/null 2>&1; then
      READY=1
      break
    fi
    if [ "$READY_DELAY" != "0" ]; then
      sleep "$READY_DELAY"
    fi
  done
  [ "$READY" -eq 1 ] || fail "step readiness failed: https://${DR_HOST}/actuator/health/readiness did not pass within ${READY_ATTEMPTS} attempts"
fi

# Step 6: switch DNS or ingress only after readiness has passed.
step "RTO <= 165m" "dns-switch" "point awap.example.com at ${DR_HOST} and annotate the DR ingress"
if [ "$DRY_RUN" -eq 1 ]; then
  echo "dr-failover: command: update CNAME awap.example.com -> ${DR_HOST} (or set DNS_SWITCH_CMD)"
  echo "dr-failover: command: ${KUBECTL_CMD} -n ${DR_NAMESPACE} annotate ingress awap-ingress awap.io/failover-active=$(date -u +%Y-%m-%dT%H:%M:%SZ) --overwrite"
else
  if [ -n "$DNS_SWITCH_CMD" ]; then
    sh -ec "$DNS_SWITCH_CMD" || fail "step dns-switch failed: DNS_SWITCH_CMD exited non-zero"
  else
    echo "dr-failover: DNS switch command: update CNAME awap.example.com to ${DR_HOST} (or set DNS_SWITCH_CMD)"
  fi
  "${KUBECTL_CMD}" -n "$DR_NAMESPACE" annotate ingress awap-ingress \
    "awap.io/failover-active=$(date -u +%Y-%m-%dT%H:%M:%SZ)" --overwrite >/dev/null ||
    fail "step dns-switch failed: could not annotate the DR ingress"
fi

# Step 7: record the timeline and measured RTO/RPO in the drill evidence.
step "RTO <= 240m" "record" "capture timeline, measured RTO and RPO in the quarterly drill evidence"
echo "dr-failover: completed all failover steps; rollback a false alarm by restoring the old DNS target after confirming the DR cluster is drained"
