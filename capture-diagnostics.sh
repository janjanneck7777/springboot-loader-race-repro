#!/usr/bin/env bash
# Runs the reproducing arm (buggy jar + Elastic APM agent) in a loop until it
# reproduces the Spring Boot 4 nested-jar loader race, then leaves behind a
# complete diagnostic bundle for the maintainers.
#
# On a hit, the bundle (under ./diagnostics/hit-<timestamp>-pid<pid>/) contains:
#   - forensic-report.txt         the analysed report (root-cause verdict,
#                                 concurrent-jar-access stacks, ledgers, GC, env)
#   - threaddump-at-failure.txt   full thread dump snapshotted at the instant of failure
#   - stderr.log                  raw captured stderr (driver logs + original stack traces)
#   - classload.log               -Xlog:class+load trace (who loaded which class, when)
#   - jvm.log                     -Xlog gc + class loading/unloading trace
#   - repro.jfr                   Flight Recorder recording (unless JFR=off)
#
# Usage: ./capture-diagnostics.sh [max-iterations]   (default: 400)
# Env:   HOSTS=<n>   number of dummy replica-set hosts (default 8; more = more contention)
#        JFR=off     disable Flight Recording (lower per-iteration overhead)
set -uo pipefail   # NOTE: deliberately no `-e`; the java call returns non-zero on a hit.
cd "$(dirname "$0")"

MAX_ITER="${1:-400}"
HOSTS="${HOSTS:-8}"

echo "== Building buggy jar (with Elastic APM agent, no requiresUnpack) =="
./gradlew --quiet clean bootJar || { echo "build failed"; exit 3; }
JAR="build/libs/loader-race-repro-buggy.jar"

jfr_flag=()
if [[ "${JFR:-on}" != "off" ]]; then
  jfr_flag=("-XX:StartFlightRecording:name=repro,dumponexit=true,filename=__JFR__,settings=profile")
fi

echo "== Hunting for a reproduction (max $MAX_ITER iterations, hosts=$HOSTS, jfr=${JFR:-on}) =="
for ((i = 1; i <= MAX_ITER; i++)); do
  workdir="$(mktemp -d)"

  # Per-attempt JVM diagnostics, written to a temp dir; kept only on a hit.
  # The -Xlog selectors contain '*'/',' so they are single-quoted to avoid
  # shell globbing/splitting.
  attempt_jfr=()
  if ((${#jfr_flag[@]})); then
    attempt_jfr=("${jfr_flag[0]/__JFR__/$workdir/repro.jfr}")
  fi

  java \
    -XX:+EnableDynamicAgentLoading \
    -Dhosts="$HOSTS" \
    -Dreport.dir="$workdir/diagnostics" \
    "-Xlog:class+load=info:file=$workdir/classload.log:uptime,tid,level" \
    "-Xlog:gc*,class+unload=info:file=$workdir/jvm.log:uptime,tid,level" \
    "${attempt_jfr[@]}" \
    -jar "$JAR" >"$workdir/stdout-stderr.log" 2>&1
  rc=$?

  # Did the repro write a structured hit report?
  hitdir=""
  if [[ -d "$workdir/diagnostics" ]]; then
    for d in "$workdir"/diagnostics/hit-*; do
      [[ -d "$d" ]] && hitdir="$d" && break
    done
  fi

  if [[ -n "$hitdir" ]]; then
    cp -f "$workdir/classload.log" "$hitdir/" 2>/dev/null || true
    cp -f "$workdir/jvm.log" "$hitdir/" 2>/dev/null || true
    cp -f "$workdir/repro.jfr" "$hitdir/" 2>/dev/null || true
    cp -f "$workdir/stdout-stderr.log" "$hitdir/" 2>/dev/null || true

    final="diagnostics/$(basename "$hitdir")"
    mkdir -p diagnostics
    rm -rf "$final"
    cp -R "$hitdir" "$final"
    rm -rf "$workdir"

    echo
    echo "== REPRODUCED on iteration $i =="
    echo "== Diagnostic bundle: $final =="
    echo
    echo "Files:"
    ls -la "$final"
    echo
    echo "Root-cause verdict:"
    sed -n '/2\. Automated root-cause analysis/,/^signals:/p' "$final/forensic-report.txt" | sed 's/^/    /'
    exit 0
  fi

  if [[ $rc -ne 0 ]]; then
    echo "!! JVM exited $rc on iteration $i without writing a diagnostic report."
    echo "!! This usually means a JVM launch/flag error, not a reproduction. Output:"
    tail -20 "$workdir/stdout-stderr.log" 2>/dev/null | sed 's/^/     /'
    rm -rf "$workdir"
    exit 2
  fi

  rm -rf "$workdir"
  if (( i % 20 == 0 )); then
    echo "  ...$i iterations, no reproduction yet"
  fi
done

echo "== No reproduction in $MAX_ITER iterations. The race is timing-dependent;"
echo "   try again, increase iterations, raise HOSTS (env), disable JFR (JFR=off),"
echo "   or run on the target runtime (fresh container, cold page cache). =="
exit 1
