#!/usr/bin/env sh
#
# Plain-text secret gate (issue #98, "secrets" item).
#
# Fails the build when a plain-text secret leaks into the repository. The primary
# delivery mechanism is External Secrets + Vault
# (infra/k8s/base/external-secrets.yaml); this script is the defense-in-depth
# check that prod configuration must come from Vault rather than from committed
# plain text.
#
# Usage:
#   scripts/check-secrets.sh
#
# Exits 0 when clean, 1 when a suspicious plain-text secret is detected.
set -eu

cd "$(dirname "$0")/.."

FAILED=0

# 1. Secret manifests must never contain raw `stringData` (plain text).
if grep -rEn '^\s+stringData:' infra/k8s 2>/dev/null; then
  echo "check-secrets: FAIL plain-text stringData found in Kubernetes manifests" >&2
  FAILED=1
fi

# 2. No committed plain-text password/secret literals outside allowed env examples.
#    Allowed: env examples (documented placeholders only) and *.md docs. Local
#    vendor, build and report directories are skipped so a dirty developer tree
#    behaves like the clean CI checkout.
HITS=$(grep -rInE '(password|secret|token|api[-_]?key)\s*[:=]\s*["'"'"'][^"'"'"'$<>]{6,}' \
  --include='*.yml' --include='*.yaml' --include='*.properties' --include='*.env' \
  --exclude='.env.example' \
  --exclude-dir=node_modules --exclude-dir=.git --exclude-dir=target --exclude-dir=.next \
  --exclude-dir=coverage --exclude-dir=build --exclude-dir=dist \
  . 2>/dev/null | grep -v 'docs/' || true)

if [ -n "$HITS" ]; then
  echo "check-secrets: FAIL possible plain-text secret literals:" >&2
  printf '%s\n' "$HITS" >&2
  FAILED=1
fi

# 3. Run a working-tree gitleaks scan when available, matching the CI Secret Scan
#    job (`--no-git` with the repository config). Findings are filtered to files
#    git tracks, so ignored build output from a dirty tree cannot fail the gate
#    while a committed or staged secret always does. Missing or unparsable
#    reports fail closed.
if command -v gitleaks >/dev/null 2>&1; then
  REPORT=$(mktemp)
  cleanup() {
    rm -f "$REPORT"
  }
  trap cleanup EXIT HUP INT TERM
  if ! gitleaks detect --source . --no-git --config .gitleaks.toml --redact \
    --report-format json --report-path "$REPORT" >/dev/null 2>&1; then
    if [ ! -s "$REPORT" ]; then
      echo "check-secrets: FAIL gitleaks exited without writing a report" >&2
      FAILED=1
    elif ! node -e '
      const fs = require("fs");
      const { execFileSync } = require("child_process");
      let findings;
      try {
        findings = JSON.parse(fs.readFileSync(process.argv[1], "utf8"));
      } catch (error) {
        console.error(`check-secrets: FAIL gitleaks report is not valid JSON (${error.message})`);
        process.exit(3);
      }
      if (!Array.isArray(findings)) {
        console.error("check-secrets: FAIL gitleaks report is not an array");
        process.exit(3);
      }
      const tracked = new Set(
        execFileSync("git", ["ls-files"], { encoding: "utf8" }).split("\n").filter(Boolean),
      );
      const hits = findings.filter((finding) =>
        tracked.has(String(finding.File ?? "").replace(/^\.\//, "")),
      );
      for (const hit of hits) {
        console.error(`  ${hit.File}:${hit.StartLine} ${hit.RuleID}`);
      }
      process.exit(hits.length > 0 ? 1 : 0);
    ' "$REPORT"; then
      echo "check-secrets: FAIL gitleaks detected secrets in tracked files" >&2
      FAILED=1
    fi
  fi
  cleanup
  trap - EXIT HUP INT TERM
else
  echo "check-secrets: gitleaks not installed; skipping working-tree scan (CI runs it)"
fi

if [ "$FAILED" -ne 0 ]; then
  echo "check-secrets: FAILED" >&2
  exit 1
fi

echo "check-secrets: OK no plain-text secrets committed"
