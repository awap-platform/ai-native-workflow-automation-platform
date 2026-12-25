#!/usr/bin/env sh
#
# Compliance inventory enforcement (issue #98, "compliance" item; issue #647 fixtures).
#
# Ensures every relative file referenced by docs/compliance-inventory.md exists and every
# control-map row names an implementation reference. Exits 0 when the inventory is intact,
# 1 when a referenced file is missing or a claim has no implementation reference, 2 on usage
# or missing inventory fixture.
#
# Environment overrides (tests):
#   COMPLIANCE_ROOT       repository root containing docs/compliance-inventory.md
#   COMPLIANCE_INVENTORY  explicit inventory path
set -eu

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
ROOT="${COMPLIANCE_ROOT:-$(CDPATH= cd -- "$SCRIPT_DIR/.." && pwd)}"
INVENTORY="${COMPLIANCE_INVENTORY:-$ROOT/docs/compliance-inventory.md}"

if [ ! -r "$INVENTORY" ]; then
  echo "check-compliance: ERROR inventory not readable: $INVENTORY" >&2
  exit 2
fi

INVENTORY_DIR=$(CDPATH= cd -- "$(dirname -- "$INVENTORY")" && pwd)
MISSING=0

# Every relative Markdown link must resolve from the inventory directory.
for ref in $(grep -oE '\]\([^)#]+' "$INVENTORY" | sed -E 's/^\]\(//' | sort -u); do
  case "$ref" in
    http://*|https://*|mailto:*|'') continue ;;
  esac
  resolved="$INVENTORY_DIR/${ref}"
  if [ ! -e "$resolved" ]; then
    echo "check-compliance: FAIL referenced file missing: $resolved" >&2
    MISSING=1
  fi
done

# Every claim row in the control map must cite an implementation reference link.
IN_CONTROL_MAP=0
while IFS= read -r line; do
  case "$line" in
    '## Control → implementation map'*) IN_CONTROL_MAP=1; continue ;;
    '## '*) IN_CONTROL_MAP=0; continue ;;
  esac
  [ "$IN_CONTROL_MAP" -eq 1 ] || continue
  case "$line" in
    '|'*) ;;
    *) continue ;;
  esac
  case "$line" in
    '| Control '*|'|---'*) continue ;;
  esac
  if ! printf '%s\n' "$line" | grep -qE '\]\([^)#]+'; then
    echo "check-compliance: FAIL inventory claim lacks an implementation reference: $line" >&2
    MISSING=1
  fi
done < "$INVENTORY"

if [ "$MISSING" -ne 0 ]; then
  echo "check-compliance: FAILED" >&2
  exit 1
fi

echo "check-compliance: OK all compliance inventory references resolve"
