#!/usr/bin/env sh
# End-to-end PostgreSQL point-in-time-recovery RPO drill (issue 637).
#
# Starts a throwaway source PostgreSQL with WAL archiving, takes a physical base backup, seeds
# timestamped canary rows before and after a chosen UTC target timestamp, restores the base backup
# plus archived WAL to that timestamp in a throwaway target container, asserts the canary boundary
# and computes measured RPO. It fails above 900 seconds and writes JSON + Markdown evidence.
#
# Usage:
#   scripts/pitr-drill.sh [--evidence-dir DIR] [--max-rpo-seconds N] [--commit SHA] [--run-id ID]
#                         [--canary-before N] [--canary-after N] [--canary-interval-seconds N]
# Environment: PITR_PG_IMAGE (default postgres:16-alpine)
set -eu

PITR_PG_IMAGE="${PITR_PG_IMAGE:-postgres:16-alpine}"
EVIDENCE_DIR="docs/release/evidence"
MAX_RPO_SECONDS=900
COMMIT=$(git rev-parse --short=12 HEAD 2>/dev/null || echo "0000000")
RUN_ID="${GITHUB_RUN_ID:-local}"
CANARY_BEFORE=2
CANARY_AFTER=1
CANARY_INTERVAL_SECONDS=2
KEEP=0

usage() {
  if [ -n "${1:-}" ]; then echo "pitr-drill: $1" >&2; fi
  echo "usage: $0 [--evidence-dir DIR] [--max-rpo-seconds N] [--commit SHA] [--run-id ID] [--canary-before N] [--canary-after N] [--canary-interval-seconds N] [--keep]" >&2
  exit 2
}

while [ "$#" -gt 0 ]; do
  case "$1" in
    --evidence-dir|--max-rpo-seconds|--commit|--run-id|--canary-before|--canary-after|--canary-interval-seconds)
      [ "$#" -ge 2 ] || usage "missing value for $1"
      case "$1" in
        --evidence-dir) EVIDENCE_DIR="$2" ;;
        --max-rpo-seconds) MAX_RPO_SECONDS="$2" ;;
        --commit) COMMIT="$2" ;;
        --run-id) RUN_ID="$2" ;;
        --canary-before) CANARY_BEFORE="$2" ;;
        --canary-after) CANARY_AFTER="$2" ;;
        --canary-interval-seconds) CANARY_INTERVAL_SECONDS="$2" ;;
      esac
      shift 2
      ;;
    --keep) KEEP=1; shift ;;
    -h|--help) usage ;;
    *) usage "unknown option: $1" ;;
  esac
done

for value in "$MAX_RPO_SECONDS" "$CANARY_BEFORE" "$CANARY_AFTER" "$CANARY_INTERVAL_SECONDS"; do
  case "$value" in
    ''|*[!0-9]*) usage "numeric options must be non-negative integers" ;;
  esac
done
[ "$CANARY_BEFORE" -ge 1 ] || usage "--canary-before must be at least 1"
[ "$CANARY_AFTER" -ge 1 ] || usage "--canary-after must be at least 1"
[ "$CANARY_INTERVAL_SECONDS" -ge 1 ] || usage "--canary-interval-seconds must be at least 1"
[ "$MAX_RPO_SECONDS" -ge 1 ] || usage "--max-rpo-seconds must be at least 1"

TMP=$(mktemp -d)
chmod 777 "$TMP"
mkdir -p "$TMP/source-data" "$TMP/target-data" "$TMP/wal" "$TMP/base"
chmod 777 "$TMP/source-data" "$TMP/target-data" "$TMP/wal" "$TMP/base"
SOURCE="awap-pitr-source-$$"
TARGET="awap-pitr-target-$$"
BASE_NAME="base-$(date -u +%Y%m%dT%H%M%SZ).tar"

cleanup() {
  docker rm -f "$SOURCE" "$TARGET" >/dev/null 2>&1 || true
  if [ "$KEEP" -eq 1 ]; then
    echo "pitr-drill: kept temporary workspace $TMP" >&2
  else
    rm -rf "$TMP" 2>/dev/null || docker run --rm -v "$TMP:/cleanup" "$PITR_PG_IMAGE" sh -c 'rm -rf /cleanup/*' >/dev/null 2>&1 || true
    rmdir "$TMP" 2>/dev/null || true
  fi
}
trap cleanup EXIT INT TERM

fail() {
  echo "pitr-drill: ALERT $1" >&2
  exit 1
}

docker run -d --name "$SOURCE" \
  -e POSTGRES_USER=awap -e POSTGRES_PASSWORD=awapdrill -e POSTGRES_DB=awap \
  -e PGDATA=/var/lib/postgresql/data/pgdata \
  -v "$TMP/source-data:/var/lib/postgresql/data" \
  -v "$TMP/wal:/wal-archive" \
  "$PITR_PG_IMAGE" postgres -c wal_level=replica -c archive_mode=on -c archive_timeout=5 \
  -c 'archive_command=cp %p /wal-archive/%f && sync' >/dev/null

ready=0
i=0
while [ "$i" -lt 60 ]; do
  if docker exec "$SOURCE" pg_isready -U awap -d awap >/dev/null 2>&1; then ready=1; break; fi
  i=$((i + 1))
  sleep 1
done
[ "$ready" -eq 1 ] || fail "source PostgreSQL never became ready"

# Physical base backup before the canary rows so the restored rows must come from WAL replay.
docker exec "$SOURCE" env PGPASSWORD=awapdrill pg_basebackup -h 127.0.0.1 -U awap -D /tmp/base -Ft -X none >/dev/null 2>&1 || fail "base backup failed"
docker cp "$SOURCE:/tmp/base/base.tar" "$TMP/$BASE_NAME" >/dev/null || fail "base backup tar was not produced"

docker exec "$SOURCE" psql -U awap -d awap -v ON_ERROR_STOP=1 -q \
  -c "CREATE TABLE pitr_canary(id bigserial primary key, created_at timestamptz not null default clock_timestamp());" \
  >/dev/null || fail "canary table creation failed"

i=0
while [ "$i" -lt "$CANARY_BEFORE" ]; do
  docker exec "$SOURCE" psql -U awap -d awap -v ON_ERROR_STOP=1 -q \
    -c "INSERT INTO pitr_canary DEFAULT VALUES;" >/dev/null || fail "seeding before-target canary rows failed"
  i=$((i + 1))
  sleep "$CANARY_INTERVAL_SECONDS"
done

TARGET_UTC=$(date -u +%Y-%m-%dT%H:%M:%S.000Z)
sleep 1

i=0
while [ "$i" -lt "$CANARY_AFTER" ]; do
  docker exec "$SOURCE" psql -U awap -d awap -v ON_ERROR_STOP=1 -q \
    -c "INSERT INTO pitr_canary DEFAULT VALUES;" >/dev/null || fail "seeding after-target canary rows failed"
  i=$((i + 1))
  sleep 1
done

docker exec "$SOURCE" psql -U awap -d awap -Atc "SELECT pg_switch_wal();" >/dev/null || fail "WAL switch failed"
i=0
while [ "$i" -lt 30 ]; do
  ARCHIVED=$(find "$TMP/wal" -type f 2>/dev/null | wc -l | tr -d ' ')
  if [ "$ARCHIVED" -ge 2 ]; then break; fi
  i=$((i + 1))
  sleep 1
done
docker stop -t 5 "$SOURCE" >/dev/null || fail "source container did not stop cleanly"
WAL_COUNT=$(find "$TMP/wal" -type f 2>/dev/null | wc -l | tr -d ' ')
[ "$WAL_COUNT" -ge 1 ] || fail "no WAL segments were archived"

TARGET_DB=$(printf '%s' "$TARGET_UTC" | sed 's/T/ /; s/Z/+00:00/')
cat > "$TMP/auto.conf" <<RECOVERY
restore_command = 'cp /wal-archive/%f %p'
recovery_target_time = '$TARGET_DB'
recovery_target_action = 'promote'
RECOVERY
: > "$TMP/recovery.signal"
chmod 644 "$TMP/auto.conf" "$TMP/recovery.signal"

docker run -d --name "$TARGET" \
  -e POSTGRES_USER=awap -e POSTGRES_PASSWORD=awapdrill -e POSTGRES_DB=awap \
  -e PGDATA=/var/lib/postgresql/data/pgdata \
  -v "$TMP/target-data:/var/lib/postgresql/data" \
  -v "$TMP/$BASE_NAME:/tmp/base.tar:ro" \
  -v "$TMP/auto.conf:/tmp/auto.conf:ro" \
  -v "$TMP/recovery.signal:/tmp/recovery.signal:ro" \
  -v "$TMP/wal:/wal-archive:ro" \
  "$PITR_PG_IMAGE" sh -ec 'mkdir -p "$PGDATA"; tar -xf /tmp/base.tar -C "$PGDATA"; cp /tmp/auto.conf "$PGDATA/postgresql.auto.conf"; cp /tmp/recovery.signal "$PGDATA/recovery.signal"; chown -R postgres:postgres /var/lib/postgresql/data; exec docker-entrypoint.sh postgres' \
  >/dev/null || fail "target PostgreSQL container could not start"

recovered=0
i=0
while [ "$i" -lt 90 ]; do
  if [ "$(docker exec "$TARGET" psql -U awap -d awap -Atc "SELECT NOT pg_is_in_recovery();" 2>/dev/null || echo f)" = "t" ]; then
    recovered=1
    break
  fi
  i=$((i + 1))
  sleep 1
done
if [ "$recovered" -ne 1 ]; then
  docker logs "$TARGET" 2>&1 | tail -40 >&2 || true
  fail "PITR restore did not complete and promote"
fi

RESULT=$(docker exec "$TARGET" psql -U awap -d awap -AtF'|' -c \
  "SELECT count(*) FILTER (WHERE created_at <= '$TARGET_UTC'), count(*) FILTER (WHERE created_at > '$TARGET_UTC'), COALESCE(to_char(max(created_at) FILTER (WHERE created_at <= '$TARGET_UTC') AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS.MS\"Z\"'), '') FROM pitr_canary;") || fail "canary query failed on restored database"
RESTORED_BEFORE=$(printf '%s' "$RESULT" | cut -d'|' -f1)
RESTORED_AFTER=$(printf '%s' "$RESULT" | cut -d'|' -f2)
LAST_RESTORED=$(printf '%s' "$RESULT" | cut -d'|' -f3)
[ -n "$LAST_RESTORED" ] || fail "no canary row before the target was restored"

node scripts/pitr-drill.mjs \
  --target-time "$TARGET_UTC" \
  --seeded-before "$CANARY_BEFORE" \
  --seeded-after "$CANARY_AFTER" \
  --restored-before "$RESTORED_BEFORE" \
  --restored-after "$RESTORED_AFTER" \
  --last-restored "$LAST_RESTORED" \
  --base-backup "$BASE_NAME" \
  --wal-segments "$WAL_COUNT" \
  --evidence-dir "$EVIDENCE_DIR" \
  --commit "$COMMIT" \
  --run-id "$RUN_ID" \
  --max-rpo-seconds "$MAX_RPO_SECONDS" \
  --generated-at "$(date -u +%Y-%m-%dT%H:%M:%SZ)"
