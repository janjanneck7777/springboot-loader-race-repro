#!/usr/bin/env bash
# Builds the "buggy" (no requiresUnpack) and "fixed" (requiresUnpack) variants
# of the loader-race repro jar and runs each N times, tallying how often the
# Spring Boot 4 nested-jar loader race (spring-boot#43290) reproduces.
#
# Both jars bundle the Elastic APM agent and attach it at startup via
# ElasticApmAttacher.attach(). The agent is the practical trigger for the race;
# the APM_OFF control arm below shows the same "buggy" loader (near-)never fails
# without it.
#
# Usage: ./run-repro.sh [iterations]   (default: 50)
set -euo pipefail
cd "$(dirname "$0")"

ITERATIONS="${1:-50}"

echo "== Building buggy jar (no requiresUnpack) =="
./gradlew --quiet clean bootJar
BUGGY_JAR="build/libs/loader-race-repro-buggy.jar"

echo "== Building fixed jar (requiresUnpack workaround) =="
./gradlew --quiet bootJar -Punpack=true
FIXED_JAR="build/libs/loader-race-repro-fixed.jar"

# -XX:+EnableDynamicAgentLoading silences the JDK warning about the APM agent
# self-attaching at runtime (it does not change behaviour).
JVM_FLAGS=("-XX:+EnableDynamicAgentLoading")

run_variant() {
  local label="$1"
  local jar="$2"
  shift 2
  local extra=("$@")
  local hits=0

  echo
  echo "== Running '$label' $ITERATIONS times: $jar =="
  for ((i = 1; i <= ITERATIONS; i++)); do
    if java "${JVM_FLAGS[@]}" "${extra[@]}" -jar "$jar" >/tmp/loader-race-repro.out 2>&1; then
      status="ok"
    else
      status="RACE"
      hits=$((hits + 1))
    fi
    printf '  run %3d/%d: %s\n' "$i" "$ITERATIONS" "$status"
  done

  printf '== %-38s: %d / %d hits ==\n' "$label" "$hits" "$ITERATIONS"
  RESULTS+=("$(printf '%-38s: %d / %d hits' "$label" "$hits" "$ITERATIONS")")
}

RESULTS=()
run_variant "buggy + APM agent (matches prod)"   "$BUGGY_JAR"
run_variant "buggy + APM DISABLED (control)"     "$BUGGY_JAR" -Dapm.off=true
run_variant "fixed (requiresUnpack) + APM agent" "$FIXED_JAR"

echo
echo "================ summary ================"
printf '%s\n' "${RESULTS[@]}"
echo "========================================="
