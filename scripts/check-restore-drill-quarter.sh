#!/usr/bin/env sh
# Ensures each calendar quarter has committed restore drill evidence, opening or updating one
# tracking issue when evidence is missing (issue 639). Usage: scripts/check-restore-drill-quarter.sh [YYYY-QN]
set -eu

EVIDENCE_DIR="${EVIDENCE_DIR:-docs/release/evidence}"
GH_CMD="${GH_CMD:-gh}"
REPO="${GITHUB_REPOSITORY:-awap-platform/ai-native-workflow-automation-platform}"
YEAR=$(date -u +%Y)
MONTH=$(date -u +%m)
case "$MONTH" in
  01|02|03) DEFAULT_QUARTER="$YEAR-Q1" ;;
  04|05|06) DEFAULT_QUARTER="$YEAR-Q2" ;;
  07|08|09) DEFAULT_QUARTER="$YEAR-Q3" ;;
  *) DEFAULT_QUARTER="$YEAR-Q4" ;;
esac
QUARTER="${1:-$DEFAULT_QUARTER}"

case "$QUARTER" in
  [0-9][0-9][0-9][0-9]-Q[1-4]) ;;
  *) echo "restore-drill-reminder: usage: $0 [YYYY-QN]" >&2; exit 2 ;;
esac

if EVIDENCE_DIR="$EVIDENCE_DIR" QUARTER="$QUARTER" node - <<'NODE'
const { readdirSync, readFileSync } = require("node:fs");
const dir = process.env.EVIDENCE_DIR;
const quarter = process.env.QUARTER;
const [year, q] = quarter.split("-Q");
const startMonth = (Number(q) - 1) * 3 + 1;
const start = Date.UTC(Number(year), startMonth - 1, 1);
const end = Date.UTC(Number(year), startMonth - 1 + 3, 1);
let files = [];
try {
  files = readdirSync(dir).filter((name) => name.startsWith("restore-rto-") && name.endsWith(".json"));
} catch {
  process.exit(1);
}
for (const file of files) {
  try {
    const record = JSON.parse(readFileSync(`${dir}/${file}`, "utf8"));
    const parsed = Date.parse(record.generatedAtUtc);
    if (Number.isFinite(parsed) && parsed >= start && parsed < end) {
      process.exit(0);
    }
  } catch {
    // ignore malformed evidence files; they are not evidence for this quarter
  }
}
process.exit(1);
NODE
then
  echo "restore-drill-reminder: $QUARTER restore drill evidence is present"
  exit 0
fi

TITLE="Quarterly restore drill $QUARTER is missing"
SEARCH="Quarterly restore drill $QUARTER in:title"
EXISTING=$($GH_CMD issue list --repo "$REPO" --state open --search "$SEARCH" --json number --jq '.[0].number' 2>/dev/null || true)
case "$EXISTING" in
  ""|"null")
    $GH_CMD issue create --repo "$REPO" --title "$TITLE" \
      --body "No committed restore drill evidence was found for $QUARTER under $EVIDENCE_DIR. Run the mandatory Restore Drill workflow, download the backup from the drill bucket and commit or upload the measured RTO/RPO evidence." \
      >/dev/null
    echo "restore-drill-reminder: opened tracking issue for $QUARTER"
    ;;
  *)
    $GH_CMD issue comment "$EXISTING" --repo "$REPO" \
      --body "Restore drill evidence for $QUARTER is still missing; the quarterly reminder ran again." \
      >/dev/null
    echo "restore-drill-reminder: updated existing tracking issue #$EXISTING for $QUARTER"
    ;;
esac
