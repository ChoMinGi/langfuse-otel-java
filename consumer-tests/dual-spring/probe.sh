#!/usr/bin/env bash
set -euo pipefail
umask 077
cd "$(dirname "$0")"
base=$(pwd -P)
out=${PROBE_OUTPUT:-"$base/.probe-output"}
mkdir -p "$out"/{m2,evidence,logs}
out=$(cd "$out" && pwd -P)
jdk=${PROBE_JDK:-21}
jdk_var="JDK_${jdk}_HOME"
if [ -n "${!jdk_var:-}" ]; then
  JAVA_HOME=${!jdk_var}
elif [ -x /usr/libexec/java_home ]; then
  JAVA_HOME=$(/usr/libexec/java_home -F -v "$jdk")
else
  echo "Set $jdk_var to the JDK $jdk installation" >&2
  exit 2
fi
export JAVA_HOME
export PATH="$JAVA_HOME/bin:$PATH" JAVA_TOOL_OPTIONS=-Djava.net.preferIPv4Stack=true
unset _JAVA_OPTIONS JDK_JAVA_OPTIONS MAVEN_ARGS MAVEN_OPTS SPRING_APPLICATION_JSON
for k in $(compgen -e); do
 case "$k" in OTEL_*|LANGFUSE_*|OPENAI_*|SPRING_*|MANAGEMENT_*) unset "$k";; esac
done
label=$1; shift
ret=0
../../mvnw -B -C -ntp -s "$base/central.xml" -Dmaven.repo.local="$out/m2" -Dmaven.repo.local.tail="${PROBE_TAIL:-$HOME/.m2/repository}" "$@" > "$out/logs/$label.log" 2>&1 || ret=$?
printf '%s\t%s\t%s\n' "$label" "$ret" "$(date -Iseconds)" | tee -a "$out/results.tsv"
grep -E '^\[ERROR\]|^\[INFO\] (BUILD |Tests run:)|^PROBE|^DUAL|^LC_|^LANGCHAIN_HOST|^REJECT|^SAMPLER|^STANDALONE|^MIXED|^CONTROL' "$out/logs/$label.log" | head -23 | cut -c1-320 || true
exit "$ret"
