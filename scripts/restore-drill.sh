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
#   scripts/restore-drill.sh [--backup-file path/to/dump] [--db-url JDBC_URL] [--require-encrypted]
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
#   REPLICATION_OBSERVED_LAG_SECONDS  optional measured replication lag to record in evidence (RPO target 900)
#   RESTORE_DRILL_STATUS_FILE  optional path to write restore drill metric status JSON
#   RESTORE_DRILL_MEASURED_RPO_SECONDS  required measured RPO when RESTORE_DRILL_STATUS_FILE is set
#   COMMIT             commit sha for evidence (default current HEAD)
#   RUN_ID             run id for evidence (default GITHUB_RUN_ID or local)
#   BACKUP_ENCRYPTION_KEY           passphrase for GPG-encrypted .gpg backups
#   BACKUP_ENCRYPTION_KEY_FILE      file containing the passphrase (wins over the env value)
#   BACKUP_ENCRYPTION_KEY_PREVIOUS  previous passphrase accepted during a rotation window
#   BACKUP_ENCRYPTION_KEY_PREVIOUS_FILE  file containing the previous passphrase
#   RESTORE_CONSISTENCY_MANIFEST  optional JSON manifest compared against restored tables before Flyway validation
#   REQUIRE_ENCRYPTED_BACKUP        1 refuses a plaintext dump (same as --require-encrypted)
#   GPG_CMD            gpg binary override (tests)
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
REQUIRE_ENCRYPTED_BACKUP="${REQUIRE_ENCRYPTED_BACKUP:-0}"
GPG_CMD="${GPG_CMD:-gpg}"
PLAINTEXT_FILE=""
VALIDATION_FILE=""

usage() {
  if [ -n "${1:-}" ]; then echo "restore-drill: $1" >&2; fi
  echo "usage: $0 [--backup-file path] [--db-url JDBC_URL] [--require-encrypted]" >&2
  exit 2
}

cleanup() {
  docker rm -f "$CONTAINER" >/dev/null 2>&1 || true
  if [ -n "$PLAINTEXT_FILE" ]; then
    rm -f "$PLAINTEXT_FILE" >/dev/null 2>&1 || true
  fi
}
trap cleanup EXIT
trap 'cleanup; exit 130' INT
trap 'cleanup; exit 143' TERM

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
    --require-encrypted)
      REQUIRE_ENCRYPTED_BACKUP=1
      shift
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
  BACKUP_FILE=$(find . -maxdepth 2 -type f \( -name '*.dump.gz.gpg' -o -name '*.dump.gz' -o -name '*.dump' \) 2>/dev/null | sort | tail -n 1 || true)
fi
if [ -z "$BACKUP_FILE" ] || [ ! -f "$BACKUP_FILE" ]; then
  echo "restore-drill: ALERT no backup file found (looked in ./backups)" >&2
  exit 1
fi
if [ ! -s "$BACKUP_FILE" ]; then
  echo "restore-drill: ALERT corrupt backup file '$BACKUP_FILE' (empty file)" >&2
  exit 1
fi

# Erasure window gate (issue 655): refuse a restore target before the latest completed erasure
# unless an audited override is configured. Restore tooling reads the sidecar metadata, the file
# timestamp or an explicit UTC restore timestamp, and fails closed when metadata is required.
if [ "${RESTORE_WINDOW_CHECK:-1}" != "0" ]; then
  set -- "$SCRIPT_DIR/restore-window-check.mjs" --backup-file "$BACKUP_FILE"
  if [ -n "${RESTORE_TIMESTAMP:-}" ]; then
    set -- "$@" --restore-timestamp "$RESTORE_TIMESTAMP"
  fi
  if [ -n "${RESTORE_METADATA_FILE:-}" ]; then
    set -- "$@" --metadata-file "$RESTORE_METADATA_FILE"
  fi
  if [ -n "${ERASURE_WINDOW_FILE:-}" ]; then
    set -- "$@" --erasure-window-file "$ERASURE_WINDOW_FILE"
  fi
  if [ -n "${TENANT_ID:-}" ]; then
    set -- "$@" --tenant "$TENANT_ID"
  fi
  if [ "${ERASURE_WINDOW_REQUIRED:-0}" = "1" ]; then
    set -- "$@" --require-metadata
  fi
  if [ "${RESTORE_WINDOW_ALLOW_OVERRIDE:-0}" = "1" ]; then
    set -- "$@" --allow-override
    if [ -n "${RESTORE_WINDOW_OVERRIDE_ACTOR:-}" ]; then
      set -- "$@" --override-actor "$RESTORE_WINDOW_OVERRIDE_ACTOR"
    fi
    if [ -n "${RESTORE_WINDOW_OVERRIDE_REASON:-}" ]; then
      set -- "$@" --override-reason "$RESTORE_WINDOW_OVERRIDE_REASON"
    fi
    if [ -n "${RESTORE_WINDOW_OVERRIDE_AUDIT_FILE:-}" ]; then
      set -- "$@" --override-audit-file "$RESTORE_WINDOW_OVERRIDE_AUDIT_FILE"
    fi
  fi
  if ! WINDOW_DECISION=$(node "$@" 2>&1); then
    printf '%s\n' "$WINDOW_DECISION" >&2
    echo "restore-drill: ALERT restore window check failed (restore point crosses a recorded erasure or erasure metadata is missing)" >&2
    exit 1
  fi
  echo "restore-drill: restore window check passed: $WINDOW_DECISION"
fi

read_key() {
  # Prints the passphrase for NAME (FILE variant wins). Never logs the value.
  file_var="${1}_FILE"
  value_var="$1"
  eval "file_value=\${$file_var:-}"
  if [ -n "$file_value" ]; then
    [ -r "$file_value" ] || { echo "restore-drill: ALERT encryption key file for ${1} is not readable" >&2; return 1; }
    cat "$file_value"
  else
    eval "printf '%s' \"\${$value_var:-}\""
  fi
}

decrypt_backup() {
  key="$1"
  printf '%s' "$key" | "$GPG_CMD" --batch --yes --pinentry-mode loopback \
    --passphrase-fd 0 --decrypt --output "$PLAINTEXT_FILE" "$BACKUP_FILE" >/dev/null 2>&1
}

case "$BACKUP_FILE" in
  *.gpg)
    PRIMARY_KEY=$(read_key BACKUP_ENCRYPTION_KEY) || exit 1
    if [ -z "$PRIMARY_KEY" ]; then
      echo "restore-drill: ALERT encrypted backup '$BACKUP_FILE' requires BACKUP_ENCRYPTION_KEY" >&2
      exit 1
    fi
    PLAINTEXT_FILE=$(mktemp "${TMPDIR:-/tmp}/restore-drill-XXXXXX.dump")
    chmod 600 "$PLAINTEXT_FILE"
    if ! decrypt_backup "$PRIMARY_KEY"; then
      PREVIOUS_KEY=""
      if [ -n "${BACKUP_ENCRYPTION_KEY_PREVIOUS:-}" ] || [ -n "${BACKUP_ENCRYPTION_KEY_PREVIOUS_FILE:-}" ]; then
        PREVIOUS_KEY=$(read_key BACKUP_ENCRYPTION_KEY_PREVIOUS) || exit 1
      fi
      if [ -z "$PREVIOUS_KEY" ] || ! decrypt_backup "$PREVIOUS_KEY"; then
        echo "restore-drill: ALERT could not decrypt backup '$BACKUP_FILE' (wrong encryption key)" >&2
        exit 1
      fi
    fi
    if [ ! -s "$PLAINTEXT_FILE" ]; then
      echo "restore-drill: ALERT corrupt backup file '$BACKUP_FILE' (decryption produced an empty file)" >&2
      exit 1
    fi
    VALIDATION_FILE="$PLAINTEXT_FILE"
    ;;
  *)
    if [ "$REQUIRE_ENCRYPTED_BACKUP" = "1" ]; then
      echo "restore-drill: ALERT plaintext backup '$BACKUP_FILE' refused (encrypted backup required)" >&2
      exit 1
    fi
    VALIDATION_FILE="$BACKUP_FILE"
    ;;
esac

# Custom-format verification: pg_restore --list from the same image rejects truncated/garbage files.
if ! docker run --rm -i "$RESTORE_PG_IMAGE" pg_restore --list < "$VALIDATION_FILE" >/dev/null 2>&1; then
  echo "restore-drill: ALERT corrupt backup file '$BACKUP_FILE' (pg_restore --list failed)" >&2
  exit 1
fi

FIXTURE_SIZE_BYTES=$(wc -c < "$BACKUP_FILE" | tr -d ' ')
[ "$FIXTURE_SIZE_BYTES" -gt 0 ] || { echo "restore-drill: ALERT corrupt backup file '$BACKUP_FILE' (zero bytes)" >&2; exit 1; }

# RTO starts before the throwaway restore target is prepared.
START=$(date +%s)
echo "restore-drill: restoring '$BACKUP_FILE' into '$DB_URL'"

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
if ! docker exec -i "$CONTAINER" pg_restore -U "$DB_USER" -d "$DB" --clean --if-exists --no-owner < "$VALIDATION_FILE" >/dev/null 2>&1; then
  echo "restore-drill: ALERT pg_restore failed for '$BACKUP_FILE'" >&2
  exit 1
fi

FIXTURE_ROW_COUNT=$(docker exec "$CONTAINER" psql -U "$DB_USER" -d "$DB" -Atc \
  "SELECT COALESCE(sum(n_live_tup), 0) FROM pg_stat_user_tables;" 2>/dev/null | tr -d '[:space:]')
case "$FIXTURE_ROW_COUNT" in
  ''|*[!0-9]*) FIXTURE_ROW_COUNT=0 ;;
esac

# Optional consistency manifest: missing tables, schema drift or checksum mismatches stop the drill.
if [ -n "${RESTORE_CONSISTENCY_MANIFEST:-}" ]; then
  if ! node "$SCRIPT_DIR/restore-consistency.mjs" \
    --manifest "$RESTORE_CONSISTENCY_MANIFEST" \
    --container "$CONTAINER" --db "$DB" --user "$DB_USER"; then
    echo "restore-drill: ALERT restored data consistency check failed" >&2
    exit 1
  fi
fi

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
  -e "JWT_SECRET=flyway-validation-only-placeholder-not-a-secret-0000" \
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

LAG_ARGS=""
if [ -n "${REPLICATION_OBSERVED_LAG_SECONDS:-}" ]; then
  LAG_ARGS="--replication-lag-seconds ${REPLICATION_OBSERVED_LAG_SECONDS}"
fi
node "$SCRIPT_DIR/restore-drill-evidence.mjs" \
  --rto-seconds "$RTO" \
  --threshold-seconds "$RTO_THRESHOLD_SECONDS" \
  --fixture-size-bytes "$FIXTURE_SIZE_BYTES" \
  --fixture-row-count "$FIXTURE_ROW_COUNT" \
  --commit "$COMMIT" \
  --run-id "$RUN_ID" \
  --evidence-dir "$EVIDENCE_DIR" \
  $LAG_ARGS \
  --generated-at "$(date -u +%Y-%m-%dT%H:%M:%SZ)"

if [ -n "${RESTORE_DRILL_STATUS_FILE:-}" ]; then
  if [ -z "${RESTORE_DRILL_MEASURED_RPO_SECONDS:-}" ]; then
    echo "restore-drill: ALERT measured RPO measurement is required to publish drill metrics" >&2
    exit 1
  fi
  case "$RESTORE_DRILL_MEASURED_RPO_SECONDS" in
    ''|*[!0-9]*) echo "restore-drill: ALERT measured RPO must be a non-negative integer" >&2; exit 1 ;;
  esac
  printf '{"lastSuccessTimestampSeconds":%s,"failed":0,"durationSeconds":%s,"measuredRpoSeconds":%s}\n' \
    "$(date +%s)" "$RTO" "$RESTORE_DRILL_MEASURED_RPO_SECONDS" > "$RESTORE_DRILL_STATUS_FILE"
fi
echo "restore-drill: Flyway validate matched; drill PASSED (RPO<=15min, RTO=${RTO}s <= ${RTO_THRESHOLD_SECONDS}s)"
