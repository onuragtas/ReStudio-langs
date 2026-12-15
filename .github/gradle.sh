#!/usr/bin/env bash
# Runs Gradle and starts it again when Maven Central refuses a download with "429 Too Many Requests".
# The runners of GitHub share their addresses, so the limit can come at the first download. It goes away after some
# minutes. Each other failure stops at once.
#
# Usage: .github/gradle.sh <Gradle arguments>
# RETRY_WAITS: the seconds before each new start, "60 120 240 300" by default.
set -uo pipefail

root="$(cd "$(dirname "$0")/.." && pwd)"
log="$(mktemp)"
for wait in ${RETRY_WAITS:-60 120 240 300} stop; do
  "${GRADLE:-$root/gradlew}" "$@" 2>&1 | tee "$log"
  status="${PIPESTATUS[0]}"
  [ "$status" -ne 0 ] || exit 0
  if [ "$wait" = stop ] || ! grep -q 'Received status code 429 from server' "$log"; then
    exit "$status"
  fi
  echo "::warning::Maven Central has a download limit. The next start is in $wait seconds."
  sleep "$wait"
done
