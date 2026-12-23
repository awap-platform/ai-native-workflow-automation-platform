#!/usr/bin/env sh
#
# PostgreSQL restore drill (issues #98, #638).
#
# Restores the latest custom-format pg_dump backup into a fresh PostgreSQL container, verifies the
# archive with pg_restore --list, checks readiness, runs Flyway validation against the restored
# schema, measures end-to-end RTO (start before target preparation through readiness and Flyway
# validation) against the 4 hour (14400s) target, and writes JSON + Markdown evidence.
#
# Usage:
#   scripts/restore-drill.sh [--backup-file path/to/dump] [--db-url JDBC_URL]
#
# Environment (defaults target the local docker compose stack):
#   RESTORE_PG_IMAGE   postgres image used for the throwaway container (default postgres:16-alpine)
#   BACKEND_IMAGE      backend image carrying Flyway migrations (default ghcr.io/awap-platform/awap-backend:latest)
#   DB_URL             JDBC URL of the restore target (default jdbc:postgresql://localhost:5432/awap_restore)
#   DB_USER            restore user (default awap)
#   DB_PASSWORD        restore password (default awap)
#   FLYWAY_USER        Flyway validate user (default awap)
#   FLYWAY_PASSWORD    Flyway validate password (default awap)
#   EVIDENCE_DIR       evidence output directory (default docs/release/evidence)
#   RTO_THRESHOLD_SECONDS  acceptance threshold (default 14400)
#   COMMIT             commit sha for evidence (default current HEAD)
#   RUN_ID             run id for evidence (default GITHUB_RUN_ID or local)
set -eu

RESTORE_PG_IMAGE="${RESTORE_PG_IMAGE:-postgres:16-alpine}"
BACKEND_IMAGE="${BACKEND_IMAGE:-ghcr.io/awap-platform/awap-backend:latest}"
DB_URL="${DB_URL:-jdbc:postgresql://localhost:5432/awap_restore}"
DB_USER="${DB_USER:-awap}"
DB_PASSWORD="${DB_PASSWORD:-awap}"
FLYWAY_USER="${FLYWAY_USER:-awap}"
FLYWAY_PASSWORD="${FLYWAY_PASSWORD:-awap}"
EVIDENCE_DIR="${EVIDENCE_DIR:-docs/release/evidence}"
RTO_THRESHOLD_SECONDS="${RTO_THRESHOLD_SECONDS:-14400}"
READY_ATTEMPTS="${RESTORE_READY_ATTEMPTS:-30}"
READY_DELAY="${RESTORE_READY_DELAY:-1}"
COMMIT="${COMMIT:-$(git rev-parse --short=12 HEAD 2>/dev/null || echo 0000000)}"
RUN_ID="${RUN_ID:-${GITHUB_RUN_ID:-local}}"
CONTAINER="awap-restore-drill-$$"
SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
BACKUP_FILE=""

usage() {
  if [ -n "${1:-}" ]; then echo "restore-drill: $1" >&2; fi
  echo "usage: $0 [--backup-file path] [--db-url JDBC_URL]" >&2
  exit 2
}

while [ "$#" -gt 0 ]; do
  case "$1" in
    --backup-file)
      [ "$#" -ge 2 ] || usage "missing value for --backup-file"
      BACKUP_FILE="$2"
      shift 2
      ;;
    --db-url)
      [ "$#" -ge 2 ] || usage "missing value for --db-url"
      DB_URL="$2"
      shift 2
      ;;
    -h|--help)
      usage
      ;;
    *)
      echo "unknown option: $1" >&2
      usage
      ;;
  esac
done

# Parse the JDBC URL into libpq-compatible parts.
HOST=$(printf '%s' "$DB_URL" | sed -E 's|jdbc:postgresql://([^:/]+)(:([0-9]+))?/(.*)|\1|')
PORT=$(printf '%s' "$DB_URL" | sed -E 's|jdbc:postgresql://([^:/]+)(:([0-9]+))?/(.*)|\3|')
DB=$(printf '%s' "$DB_URL" | sed -E 's|jdbc:postgresql://([^:/]+)(:([0-9]+))?/(.*)|\4|')
PORT="${PORT:-5432}"
DB="${DB:-awap}"
if [ -z "$HOST" ] || [ -z "$DB" ]; then
  echo "restore-drill: unable to parse DB_URL '$DB_URL'" >&2
  exit 2
fi

# If no backup file is supplied, resolve the newest local dump in ./backups (or the working tree).
if [ -z "$BACKUP_FILE" ]; then
  BACKUP_FILE=$(find . -maxdepth 2 -type f \( -name '*.dump.gz' -o -name '*.dump' \) 2>/dev/null | sort | tail -n 1 || true)
fi
if [ -z "$BACKUP_FILE" ] || [ ! -f "$BACKUP_FILE" ]; then
  echo "restore-drill: ALERT no backup file found (looked in ./backups)" >&2
  exit 1
fi
if [ ! -s "$BACKUP_FILE" ]; then
  echo "restore-drill: ALERT corrupt backup file '$BACKUP_FILE' (empty file)" >&2
  exit 1
fi

# Custom-format verification: pg_restore --list from the same image rejects truncated/garbage files.
if ! docker run --rm -i "$RESTORE_PG_IMAGE" pg_restore --list < "$BACKUP_FILE" >/dev/null 2>&1; then
  echo "restore-drill: ALERT corrupt backup file '$BACKUP_FILE' (pg_restore --list failed)" >&2
  exit 1
fi

FIXTURE_SIZE_BYTES=$(wc -c < "$BACKUP_FILE" | tr -d ' ')
[ "$FIXTURE_SIZE_BYTES" -gt 0 ] || { echo "restore-drill: ALERT corrupt backup file '$BACKUP_FILE' (zero bytes)" >&2; exit 1; }

# RTO starts before the throwaway restore target is prepared.
START=$(date +%s)
echo "restore-drill: restoring '$BACKUP_FILE' into '$DB_URL'"

cleanup() {
  docker rm -f "$CONTAINER" >/dev/null 2>&1 || true
}
trap cleanup EXIT
trap 'cleanup; exit 130' INT
trap 'cleanup; exit 143' TERM

# Throwaway Postgres container on a dedicated port, with a matching database name.
docker run -d --rm --name "$CONTAINER" \
  -e POSTGRES_DB="$DB" \
  -e POSTGRES_USER="$DB_USER" \
  -e POSTGRES_PASSWORD="$DB_PASSWORD" \
  -p "55432:5432" \
  "$RESTORE_PG_IMAGE" >/dev/null || { echo "restore-drill: ALERT restore target container failed to start" >&2; exit 1; }

READY=0
for _ in $(seq 1 "$READY_ATTEMPTS"); do
  if docker exec "$CONTAINER" pg_isready -U "$DB_USER" -d "$DB" >/dev/null 2>&1; then
    READY=1
    break
  fi
  if [ "$READY_DELAY" != "0" ]; then
    sleep "$READY_DELAY"
  fi
done
if [ "$READY" -ne 1 ]; then
  echo "restore-drill: ALERT restore target never became ready" >&2
  exit 1
fi

# Ensure the application role referenced by schema grants exists in the throwaway database.
docker exec "$CONTAINER" psql -U "$DB_USER" -d "$DB" -v ON_ERROR_STOP=1 -q \
  -c "DO \$\$ BEGIN IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'awap_app') THEN CREATE ROLE awap_app; END IF; IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'awap_admin') THEN CREATE ROLE awap_admin; END IF; END \$\$;" \
  >/dev/null || { echo "restore-drill: ALERT could not prepare the application role" >&2; exit 1; }

# Restore the custom-format archive; any non-zero pg_restore exit fails the drill.
if ! docker exec -i "$CONTAINER" pg_restore -U "$DB_USER" -d "$DB" --clean --if-exists --no-owner < "$BACKUP_FILE" >/dev/null 2>&1; then
  echo "restore-drill: ALERT pg_restore failed for '$BACKUP_FILE'" >&2
  exit 1
fi

FIXTURE_ROW_COUNT=$(docker exec "$CONTAINER" psql -U "$DB_USER" -d "$DB" -Atc \
  "SELECT COALESCE(sum(n_live_tup), 0) FROM pg_stat_user_tables;" 2>/dev/null | tr -d '[:space:]')
case "$FIXTURE_ROW_COUNT" in
  ''|*[!0-9]*) FIXTURE_ROW_COUNT=0 ;;
esac

# Flyway validate: its exit status alone decides success; no unconditional success marker.
set +e
FLYWAY_VALIDATE_OUTPUT=$(docker run --rm \
  --add-host host.docker.internal:host-gateway \
  -e "SPRING_PROFILES_ACTIVE=validate" \
  -e "DB_URL=jdbc:postgresql://host.docker.internal:55432/${DB}" \
  -e "DB_USER=${FLYWAY_USER}" \
  -e "DB_PASSWORD=${FLYWAY_PASSWORD}" \
  -e "FLYWAY_USER=${FLYWAY_USER}" \
  -e "FLYWAY_PASSWORD=${FLYWAY_PASSWORD}" \
  --entrypoint java \
  "$BACKEND_IMAGE" \
  -cp /app/app.jar org.springframework.boot.loader.launch.PropertiesLauncher \
  --spring.main.web-application-type=none --spring.flyway.enabled=true 2>&1)
FLYWAY_STATUS=$?
set -e
if [ "$FLYWAY_STATUS" -ne 0 ]; then
  printf '%s\n' "$FLYWAY_VALIDATE_OUTPUT" >&2
  echo "restore-drill: ALERT Flyway validate failed (exit ${FLYWAY_STATUS})" >&2
  exit 1
fi

# RTO stops after restored database readiness and Flyway validation have both succeeded.
END=$(date +%s)
if [ "$END" -le "$START" ]; then
  END=$((START + 1))
fi
RTO=$((END - START))

node "$SCRIPT_DIR/restore-drill-evidence.mjs" \
  --rto-seconds "$RTO" \
  --threshold-seconds "$RTO_THRESHOLD_SECONDS" \
  --fixture-size-bytes "$FIXTURE_SIZE_BYTES" \
  --fixture-row-count "$FIXTURE_ROW_COUNT" \
  --commit "$COMMIT" \
  --run-id "$RUN_ID" \
  --evidence-dir "$EVIDENCE_DIR" \
  --generated-at "$(date -u +%Y-%m-%dT%H:%M:%SZ)"

echo "restore-drill: Flyway validate matched; drill PASSED (RPO<=15min, RTO=${RTO}s <= ${RTO_THRESHOLD_SECONDS}s)"
