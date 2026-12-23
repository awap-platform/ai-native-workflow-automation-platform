#!/usr/bin/env sh
# Exercises WAL archive upload and read-back against the durable object-store prefix (issue 636).
# Usage: scripts/wal-archive-job.sh <local-wal-file>
set -eu

usage() {
  echo "usage: $0 <local-wal-file>" >&2
  exit 2
}

[ "$#" -eq 1 ] || usage
case "$1" in
  -h|--help) usage ;;
esac

LOCAL_FILE="$1"
BUCKET="${WAL_ARCHIVE_BUCKET:-awap-postgres-backups/wal}"
MC_CMD="${MC_CMD:-mc}"
if [ ! -f "$LOCAL_FILE" ]; then
  echo "wal-archive-job: ALERT local WAL segment '$LOCAL_FILE' does not exist" >&2
  exit 1
fi

NAME=$(basename "$LOCAL_FILE")
if ! $MC_CMD cp "$LOCAL_FILE" "$BUCKET/$NAME" >/dev/null 2>&1; then
  echo "wal-archive-job: ALERT object storage rejected the upload to '$BUCKET/$NAME'" >&2
  exit 1
fi

TMP=$(mktemp)
cleanup() { rm -f "$TMP"; }
trap cleanup EXIT INT TERM
if ! $MC_CMD cat "$BUCKET/$NAME" > "$TMP" 2>/dev/null; then
  echo "wal-archive-job: ALERT uploaded WAL segment could not be read back" >&2
  exit 1
fi
if ! cmp -s "$LOCAL_FILE" "$TMP"; then
  echo "wal-archive-job: ALERT read-back WAL segment differs from the upload" >&2
  exit 1
fi
echo "wal-archive-job: uploaded and verified $BUCKET/$NAME"
