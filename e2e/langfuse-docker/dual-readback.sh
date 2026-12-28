#!/usr/bin/env bash
# Sourced by run.sh after it creates the disposable TLS project and installs the reactor.
# Each application calls a loopback model once, with a real Boot exporter as an ID control.
: "${work_dir:?}" "${truststore:?}" "${script_dir:?}" "${curl_config:?}"
verify_dual_readback() {
    local major="$1" log="${work_dir}/dual-$1.log" response="${work_dir}/dual-$1.json"
    local from to marker trace root generation attempt
    from="$(date -u '+%Y-%m-%dT%H:%M:%S.000Z')"
    ./mvnw -B -ntp -f consumer-tests/dual-spring/consumer/pom.xml \
        -P"boot${major}" -Dtest=DualReadbackIT -DfailIfNoTests=true \
        -Djavax.net.ssl.trustStore="${truststore}" \
        -Djavax.net.ssl.trustStorePassword=changeit clean test | tee "${log}"
    to="$(date -u '+%Y-%m-%dT%H:%M:%S.999Z')"
    marker="$(grep '^DUAL_SENT ' "${log}")"
    if [[ ! "${marker}" =~ ^DUAL_SENT\ ${major}\ ([0-9a-f]{32})\ ([0-9a-f]{16})\ ([0-9a-f]{16})$ ]]; then
        echo "Missing or ambiguous Boot ${major} trace marker" >&2
        return 1
    fi
    trace="${BASH_REMATCH[1]}"
    root="${BASH_REMATCH[2]}"
    generation="${BASH_REMATCH[3]}"
    for ((attempt = 1; attempt <= 30; attempt++)); do
        if curl --config "${curl_config}" --fail --silent --show-error --max-time 5 \
            --get "${LANGFUSE_HOST}/api/public/v2/observations" \
            --data-urlencode "traceId=${trace}" \
            --data-urlencode "fields=core,basic,io,metadata,model,usage,trace_context" \
            --data-urlencode "fromStartTime=${from}" --data-urlencode "toStartTime=${to}" \
            --data-urlencode "limit=10" --output "${response}" && \
            jq -e --arg trace "${trace}" --arg root "${root}" --arg generation "${generation}" \
                -f "${script_dir}/dual-observations.jq" "${response}" >/dev/null; then
            jq -nc --argjson bootMajor "${major}" --arg commit "${LANGFUSE_E2E_COMMIT}" \
                --arg traceId "${trace}" --arg rootId "${root}" --arg generationId "${generation}" \
                '{bootMajor:$bootMajor, commit:$commit, traceId:$traceId, rootId:$rootId,
                  generationId:$generationId, inputTokens:11, outputTokens:7}' | sed 's/^/DUAL_READBACK /'
            return 0
        fi
        sleep 2
    done
    echo "Boot ${major} read-back failed for trace ${trace}. Expected a filtered root and one generation." >&2
    return 1
}

verify_dual_readback 3
verify_dual_readback 4
