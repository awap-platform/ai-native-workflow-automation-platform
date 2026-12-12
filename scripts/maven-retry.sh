#!/usr/bin/env bash
# Maven retry wrapper (issue 539).
#
# Maven Central answers HTTP 429 to bursts from shared CI egress IPs, and a
# five-attempt loop with a fixed sleep still fails when the throttling window is
# longer than the loop. This wrapper is the single retry policy for every Maven
# invocation in CI and in the Docker images:
#
#   * exponential backoff with jitter, capped per attempt (`--base-delay`,
#     `--max-delay`), a configurable attempt count (`--attempts`, default 10) and
#     a total wall-clock budget (`--budget`, default 1800s);
#   * `Retry-After` from the response wins over the computed delay, capped by
#     `--max-delay`;
#   * only 429, 5xx and network failures are retried. A compile error, a test
#     failure or any other 4xx fails immediately, so retries never hide a real
#     problem;
#   * any other failure exits with the command's own status, so the gate
#     contract in docs/ci-gates.md still holds.
#
# Usage:
#   scripts/maven-retry.sh [options] -- mvn -B verify
#
# Options:
#   --attempts <n>      total attempts (default 10, env MAVEN_RETRY_ATTEMPTS)
#   --budget <seconds>  wall-clock budget for all attempts (default 1800)
#   --base-delay <s>    first backoff delay (default 10, env MAVEN_RETRY_BASE_DELAY)
#   --max-delay <s>     per-attempt delay cap (default 180, env MAVEN_RETRY_MAX_DELAY)
#   -h, --help          print this help
#
# Environment:
#   MAVEN_MIRROR_URL    when set, a temporary settings.xml with a mirrorOf "*"
#                       mirror is generated and passed with -s, unless the
#                       command already carries its own -s/--settings/-gs.
#
# Exit status: 0 on success, the command's status when it fails permanently,
# 2 when the wrapper itself is called incorrectly.

set -uo pipefail

PROG=${0##*/}

attempts=${MAVEN_RETRY_ATTEMPTS:-10}
budget=1800
base_delay=${MAVEN_RETRY_BASE_DELAY:-10}
max_delay=${MAVEN_RETRY_MAX_DELAY:-180}

usage() {
  sed -n '2,40p' "$0" | sed 's/^# \{0,1\}//'
}

fail_usage() {
  printf '%s: %s\n' "$PROG" "$1" >&2
  usage >&2
  exit 2
}

is_positive_int() {
  case ${1:-} in
    '' | *[!0-9]*) return 1 ;;
  esac
  [ "$1" -gt 0 ]
}

while [ $# -gt 0 ]; do
  case $1 in
    --attempts) [ $# -ge 2 ] || fail_usage "--attempts requires a value"; attempts=$2; shift 2 ;;
    --attempts=*) attempts=${1#*=}; shift ;;
    --budget) [ $# -ge 2 ] || fail_usage "--budget requires a value"; budget=$2; shift 2 ;;
    --budget=*) budget=${1#*=}; shift ;;
    --base-delay) [ $# -ge 2 ] || fail_usage "--base-delay requires a value"; base_delay=$2; shift 2 ;;
    --base-delay=*) base_delay=${1#*=}; shift ;;
    --max-delay) [ $# -ge 2 ] || fail_usage "--max-delay requires a value"; max_delay=$2; shift 2 ;;
    --max-delay=*) max_delay=${1#*=}; shift ;;
    -h | --help) usage; exit 0 ;;
    --) shift; break ;;
    *) fail_usage "unexpected argument '$1' (put the command after --)" ;;
  esac
done

[ $# -gt 0 ] || fail_usage "no command given (usage: $PROG [options] -- mvn <args>)"
is_positive_int "$attempts" || fail_usage "--attempts must be a positive integer"
is_positive_int "$budget" || fail_usage "--budget must be a positive integer"
case $base_delay in '' | *[!0-9]*) fail_usage "--base-delay must be a non-negative integer" ;; esac
case $max_delay in '' | *[!0-9]*) fail_usage "--max-delay must be a non-negative integer" ;; esac

work_dir=$(mktemp -d 2>/dev/null || mktemp -d -t awap-maven-retry)
log_file=$work_dir/output.log
settings_file=""
cleanup() {
  [ -n "$settings_file" ] && rm -f "$settings_file"
  rm -rf "$work_dir"
}
trap cleanup EXIT

# Optional mirror: one place to point every build at a cache/proxy when
# Maven Central throttles us. The caller's own settings always win.
if [ -n "${MAVEN_MIRROR_URL:-}" ]; then
  settings_file=$work_dir/settings.xml
  escaped_url=$(printf '%s' "$MAVEN_MIRROR_URL" | sed 's/&/\&amp;/g; s/</\&lt;/g; s/>/\&gt;/g')
  cat >"$settings_file" <<XML
<?xml version="1.0" encoding="UTF-8"?>
<settings xmlns="http://maven.apache.org/SETTINGS/1.0.0">
  <mirrors>
    <mirror>
      <id>awap-mirror</id>
      <name>AWAP Maven mirror</name>
      <url>${escaped_url}</url>
      <mirrorOf>*</mirrorOf>
    </mirror>
  </mirrors>
</settings>
XML
  has_settings=0
  for arg in "$@"; do
    case $arg in
      -s | --settings | -gs | --global-settings | -s=* | --settings=* | -gs=* | --global-settings=*)
        has_settings=1
        ;;
    esac
  done
  if [ "$has_settings" -eq 0 ]; then
    set -- "$1" -s "$settings_file" "${@:2}"
  fi
  printf '%s: using Maven mirror %s\n' "$PROG" "$MAVEN_MIRROR_URL" >&2
fi

# Retryable signatures. 429 first, then 5xx, then transport failures; anything
# else (compile error, failed test, 404, checksum mismatch) fails immediately.
# Maven reports throttling in more than one shape ("status code: 429" while
# downloading a plugin, "HTTP Status: 429" while resolving a parent POM), so the
# pattern accepts any of the status phrasings.
classify_failure() {
  local file=$1
  if grep -qiE '(status code|http status|http response code|response status|returned a response status of)[^0-9]{0,12}429|429 too many requests|too many requests' "$file"; then
    printf 'throttled (429)'
  elif grep -qiE '(status code|http status|http response code|response status|returned a response status of)[^0-9]{0,12}5[0-9][0-9]' "$file"; then
    printf 'server error (5xx)'
  elif grep -qiE 'connection reset|connection timed out|read timed out|temporary failure in name resolution|network is unreachable|no route to host|ssl handshake|connection refused' "$file"; then
    printf 'network failure'
  else
    printf ''
  fi
}

retry_after_seconds() {
  grep -oiE 'retry-after:[[:space:]]*[0-9]+' "$1" | tail -n 1 | grep -oE '[0-9]+$'
}

# base * 2^(attempt-1), capped, then +/-25% jitter.
backoff_delay() {
  local n=$1 delay=$base_delay i=1 jitter
  while [ "$i" -lt "$n" ]; do
    delay=$((delay * 2))
    i=$((i + 1))
  done
  [ "$delay" -gt "$max_delay" ] && delay=$max_delay
  if [ "$delay" -gt 3 ]; then
    jitter=$((delay / 4))
    delay=$((delay - jitter + RANDOM % (2 * jitter + 1)))
  fi
  printf '%s' "$delay"
}

start=$SECONDS
attempt=1
while :; do
  attempt_start=$SECONDS
  : >"$log_file"
  "$@" 2>&1 | tee "$log_file"
  status=${PIPESTATUS[0]}
  if [ "$status" -eq 0 ]; then
    exit 0
  fi

  reason=$(classify_failure "$log_file")
  if [ -z "$reason" ]; then
    printf '%s: attempt %d/%d failed with status %d, not a retryable failure; failing fast\n' \
      "$PROG" "$attempt" "$attempts" "$status" >&2
    exit "$status"
  fi
  if [ "$attempt" -ge "$attempts" ]; then
    printf '%s: attempt %d/%d failed (%s); giving up after %ds\n' \
      "$PROG" "$attempt" "$attempts" "$reason" "$((SECONDS - start))" >&2
    exit "$status"
  fi

  delay=$(backoff_delay "$attempt")
  retry_after=$(retry_after_seconds "$log_file")
  if [ -n "$retry_after" ]; then
    delay=$retry_after
    [ "$delay" -gt "$max_delay" ] && delay=$max_delay
  fi
  if [ $((SECONDS - start + delay)) -gt "$budget" ]; then
    printf '%s: attempt %d/%d failed (%s); the %ds budget does not cover another %ds wait; giving up\n' \
      "$PROG" "$attempt" "$attempts" "$reason" "$budget" "$delay" >&2
    exit "$status"
  fi

  printf '%s: attempt %d/%d failed (%s) in %ds; retrying in %ds\n' \
    "$PROG" "$attempt" "$attempts" "$reason" "$((SECONDS - attempt_start))" "$delay" >&2
  sleep "$delay"
  attempt=$((attempt + 1))
done
