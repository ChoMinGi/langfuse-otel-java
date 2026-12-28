#!/usr/bin/env bash
# The installed artifacts stay in an isolated local repository. Never deploy.
set -euo pipefail
umask 077
cd "$(dirname "$0")"
export PROBE_OUTPUT="${PROBE_OUTPUT:-$PWD/.probe-output}"
mkdir -p "$PROBE_OUTPUT/evidence"
export PROBE_OUTPUT="$(cd "$PROBE_OUTPUT" && pwd -P)"
opts=()
if [ "${PROBE_OFFLINE:-false}" = true ]; then opts=(-o); fi
run() { bash probe.sh "$1" ${opts[@]+"${opts[@]}"} "${@:2}"; }
for jdk in ${PROBE_JDKS:-17 21}; do
  export PROBE_JDK="$jdk"
  run "matrix-$jdk-spring1009" -f consumer/pom.xml -Dai.version=1.0.9 clean test
  for boot in 3 4; do
    optsBoot=()
    if [ "$boot" = 4 ]; then optsBoot=(-Pboot4); fi
    for module in consumer lc-consumer lc-vendor mixed; do
      run "matrix-$jdk-$boot-$module" -f "$module/pom.xml" ${optsBoot[@]+"${optsBoot[@]}"} clean test
    done
    run "matrix-$jdk-$boot-control" -f mixed/pom.xml ${optsBoot[@]+"${optsBoot[@]}"} -Dcontrol=true clean test
  done
done
