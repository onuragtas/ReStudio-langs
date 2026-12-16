#!/usr/bin/env bash
# Runs Gradle with the files of Maven Central from the mirror of Google (maven-mirror.init.gradle.kts). When a download
# fails, it starts Gradle again and changes between Maven Central and the mirror: the mirror can miss a new file, and
# Maven Central refuses a busy address with "429 Too Many Requests" for more than 30 minutes (16 December 2026). Each
# other failure stops at once.
#
# Usage: .github/gradle.sh <Gradle arguments>
# RETRY_WAITS: the seconds before each new start, "0 60 120 240" by default.
set -uo pipefail

directory="$(cd "$(dirname "$0")" && pwd)"
log="$(mktemp)"
source=mirror
for wait in ${RETRY_WAITS:-0 60 120 240} stop; do
  if [ "$source" = mirror ]; then
    "${GRADLE:-$directory/../gradlew}" --init-script "$directory/maven-mirror.init.gradle.kts" "$@" 2>&1 | tee "$log"
  else
    "${GRADLE:-$directory/../gradlew}" "$@" 2>&1 | tee "$log"
  fi
  status="${PIPESTATUS[0]}"
  [ "$status" -ne 0 ] || exit 0
  if [ "$wait" = stop ] || ! grep -qE 'Received status code (429|5[0-9][0-9]) from server|Could not (find|GET|HEAD) ' "$log"; then
    exit "$status"
  fi
  if [ "$source" = mirror ]; then source="Maven Central"; else source=mirror; fi
  echo "::warning::A download failed. The next start is in $wait seconds, with $source."
  sleep "$wait"
done
