#!/usr/bin/env bash
# Runs the Villagers Gradle wrapper under the shared EpicAI verification lock.
#
# Inputs: Gradle arguments; optional EPIC_AI_API_JAR or -PepicAiApiJar=<path> naming the exact
# compile-only EpicAI-Core API artifact, and optional -PpaperApiVersion=<id>. When the caller
# names neither the API jar nor the Paper identity, the script requires exactly one sibling
# <core>/build/libs/epicai-core-api-*.jar and reads Core's reviewed paperApiVersion pin from
# <core>/gradle.properties, <core> being ../epicai_core, so both plugins compile against the same
# Paper.
# Side effects: Gradle build output only; it never deploys or touches a live server.
set -euo pipefail

PROJECT_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DEFAULT_CORE_ROOT="${PROJECT_ROOT}/../epicai_core"
CORE_ROOT="${EPIC_AI_CORE_ROOT:-${DEFAULT_CORE_ROOT}}"
LOCK_FILE="${TMPDIR:-/tmp}/epicai-gradle-serial.lock"

if [[ $# -eq 0 ]]; then
  cat <<'USAGE'
Usage: scripts/run_gradle_serial.sh <gradle-args...>

Runs the project Gradle wrapper under the shared EpicAI verification lock.
USAGE
  exit 1
fi

GRADLE_ARGS=("$@")
HAS_API_PROPERTY=false
HAS_PAPER_PROPERTY=false
for argument in "${GRADLE_ARGS[@]}"; do
  if [[ "${argument}" == -PepicAiApiJar=* ]]; then
    HAS_API_PROPERTY=true
  elif [[ "${argument}" == -PpaperApiVersion=* ]]; then
    HAS_PAPER_PROPERTY=true
  fi
done

if [[ "${HAS_API_PROPERTY}" == false && -z "${EPIC_AI_API_JAR:-}" ]]; then
  shopt -s nullglob
  API_CANDIDATES=(
    "${CORE_ROOT}/build/libs/"epicai-core-api-*.jar
  )
  shopt -u nullglob
  if [[ ${#API_CANDIDATES[@]} -ne 1 ]]; then
    printf 'Expected exactly one sibling EpicAI-Core API JAR; found %d.\n' \
      "${#API_CANDIDATES[@]}" >&2
    printf 'Build %s (./gradlew apiJar) or set EPIC_AI_API_JAR.\n' \
      "${CORE_ROOT}" >&2
    exit 1
  fi
  GRADLE_ARGS+=("-PepicAiApiJar=${API_CANDIDATES[0]}")
fi

if [[ "${HAS_PAPER_PROPERTY}" == false && -f "${CORE_ROOT}/gradle.properties" ]]; then
  CORE_PAPER="$(sed -n 's/^paperApiVersion=\(.*\)$/\1/p' "${CORE_ROOT}/gradle.properties" | head -n1)"
  if [[ -n "${CORE_PAPER}" ]]; then
    GRADLE_ARGS+=("-PpaperApiVersion=${CORE_PAPER}")
  fi
fi

cd "${PROJECT_ROOT}"
exec 9>"${LOCK_FILE}"
flock 9
exec ./gradlew "${GRADLE_ARGS[@]}"
