#!/usr/bin/env sh
# Verifies effective PostgreSQL WAL archiving settings and archive lag (issue 636).
#
# Usage: scripts/dr-verify.sh
# Environment: DR_PG_URL, PSQL_CMD (default psql), WAL_ARCHIVE_LAG_MAX_SECONDS (default 900)
set -eu

PG_URL="${DR_PG_URL:-postgresql://awap:awap@localhost:5432/awap}"
PSQL_CMD="${PSQL_CMD:-psql}"
MAX_LAG="${WAL_ARCHIVE_LAG_MAX_SECONDS:-900}"

usage() {
  echo "usage: $0" >&2
  exit 2
}

case "${1:-}" in
  -h|--help) usage ;;
  "" ) : ;;
  *) echo "unknown option: $1" >&2; usage ;;
esac

query() {
  $PSQL_CMD "$PG_URL" -Atc "$1"
}

MODE=$(query "SHOW archive_mode" | tr -d '[:space:]')
if [ "$MODE" != "on" ]; then
  echo "dr-verify: ALERT WAL archiving is disabled (archive_mode=${MODE:-unknown})" >&2
  exit 1
fi

TIMEOUT=$(query "SHOW archive_timeout" | tr -d '[:space:]')
case "$TIMEOUT" in
  ''|*[!0-9]*)
    echo "dr-verify: ALERT archive_timeout is not numeric (${TIMEOUT:-empty})" >&2
    exit 1
    ;;
esac
if [ "$TIMEOUT" -gt 900 ]; then
  echo "dr-verify: ALERT archive_timeout ${TIMEOUT}s exceeds the 900s RPO bound" >&2
  exit 1
fi

LAG=$(query "SELECT COALESCE(EXTRACT(EPOCH FROM (now() - last_archived_time))::bigint, 0) FROM pg_stat_archiver" | tr -d '[:space:]')
case "$LAG" in
  ''|*[!0-9]*)
    echo "dr-verify: ALERT archive lag is not numeric (${LAG:-empty})" >&2
    exit 1
    ;;
esac
if [ "$LAG" -gt "$MAX_LAG" ]; then
  echo "dr-verify: ALERT WAL archive lag ${LAG}s exceeds the ${MAX_LAG}s bound" >&2
  exit 1
fi

echo "dr-verify: WAL archiving active (archive_timeout=${TIMEOUT}s, archive lag ${LAG}s <= ${MAX_LAG}s)"
