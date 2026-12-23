#!/usr/bin/env sh
# Fetches the newest backup from the dedicated restore-drill bucket prefix (issue 639).
# Usage: scripts/fetch-drill-backup.sh --destination DIR
set -eu

PREFIX="${DRILL_BUCKET_PREFIX:-awap-drill-backups/drills}"
ENDPOINT="${DRILL_BACKUP_ENDPOINT:-http://minio:9000}"
MC_CMD="${MC_CMD:-mc}"
DEST="backups"

usage() {
  if [ -n "${1:-}" ]; then echo "fetch-drill-backup: $1" >&2; fi
  echo "usage: $0 [--destination DIR]" >&2
  exit 2
}

while [ "$#" -gt 0 ]; do
  case "$1" in
    --destination)
      [ "$#" -ge 2 ] || usage "missing value for --destination"
      DEST="$2"
      shift 2
      ;;
    -h|--help) usage ;;
    *) usage "unknown option: $1" ;;
  esac
done

# The drill credential may only read the dedicated sanitized drill bucket prefix.
case "$PREFIX" in
  awap-drill-backups/drills|awap-drill-backups/drills/*) ;;
  *)
    echo "fetch-drill-backup: ALERT prefix '$PREFIX' is outside the awap-drill-backups/drills drill bucket" >&2
    exit 1
    ;;
esac
case "$PREFIX" in
  *..*|//*|/*|*//*|*\\*)
    echo "fetch-drill-backup: ALERT prefix '$PREFIX' contains an invalid path segment" >&2
    exit 1
    ;;
esac

if [ -z "${DR_BACKUP_ACCESS_KEY:-}" ] || [ -z "${DR_BACKUP_SECRET_KEY:-}" ]; then
  echo "fetch-drill-backup: ALERT missing restore drill backup credentials; set DR_BACKUP_ACCESS_KEY and DR_BACKUP_SECRET_KEY" >&2
  exit 1
fi

mkdir -p "$DEST"
if ! $MC_CMD alias set drillstore "$ENDPOINT" "$DR_BACKUP_ACCESS_KEY" "$DR_BACKUP_SECRET_KEY" >/dev/null 2>&1; then
  echo "fetch-drill-backup: ALERT could not configure drill object-store client" >&2
  exit 1
fi
if ! $MC_CMD cp --recursive "drillstore/$PREFIX/" "$DEST/" >/dev/null 2>&1; then
  echo "fetch-drill-backup: ALERT could not download backups from drillstore/$PREFIX" >&2
  exit 1
fi
LATEST=$(find "$DEST" -type f 2>/dev/null | sort | tail -n 1 || true)
if [ -z "$LATEST" ]; then
  echo "fetch-drill-backup: ALERT no backup file was found in drillstore/$PREFIX" >&2
  exit 1
fi
echo "$LATEST"
