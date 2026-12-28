#!/usr/bin/env bash
# Offline fixtures for the two sanitized evidence files produced by the 4.97.0 job.
set -euo pipefail
cd "$(dirname "$0")"

commit=1234567890123456789012345678901234567890
parse() {
    jq -Rnec --arg commit "$commit" -f "$1-evidence.jq" <<<"$2"
}
reject() {
    if parse "$1" "$2" >/dev/null 2>&1; then
        echo "Unexpectedly accepted $1 evidence ($3)" >&2
        exit 1
    fi
}

rich_row() {
    printf 'P1_RICH_EVIDENCE mode=native-rich traceId=%032x spans=4 rawConversationMetadata=false chatTokens=1500' "$1"
}
a="$(rich_row 1)"
b="$(rich_row 2)"
c="$(rich_row 3)"
d="$(rich_row 4)"
first='Checking native model telemetry and conversation metadata (Spring AI 1.0.9)...'
second='Checking native model telemetry and conversation metadata (Spring AI 1.1.8)...'
rich="$first
P1_RICH_EVIDENCE mode=official traceId=ffffffffffffffffffffffffffffffff spans=4 rawConversationMetadata=true chatTokens=8
$a
$b
$second
$c
$d"
parse rich "$rich" | jq -se '
    map(.springAi) == ["1.0.9", "1.0.9", "1.1.8", "1.1.8"] and
    all(.[]; .chatTokens == 1500 and .rawConversationMetadata == false and .spans == 4)
' >/dev/null
reject rich "" empty
reject rich "${rich%"$d"}" missing
reject rich "${rich/$b/$a}" duplicate
reject rich "${rich/$d/$a}" reused-across-versions
reject rich "${rich/1.1.8/1.0.9}" repeated-version
reject rich "${rich/1.1.8/1.2.0}" unexpected-version
reject rich "${rich/1500/1501}" wrong-tokens
reject rich "${rich/false/true}" unmasked
reject rich "${rich/$b/$(rich_row 0)}" invalid-id
reject rich "$rich
$(rich_row 5)" surplus

dual_row() {
    printf 'DUAL_READBACK {"bootMajor":%d,"commit":"%s","traceId":"%032x","rootId":"%016x","generationId":"%016x","inputTokens":11,"outputTokens":7,"extra":"private"}' \
        "$1" "$commit" "$2" 1 2
}
boot3="$(dual_row 3 3)"
boot4="$(dual_row 4 4)"
dual="$boot3
$boot4"
parse dual "$dual" | jq -se '
    map(.bootMajor) == [3, 4] and all(.[]; (has("extra") | not))
' >/dev/null
reject dual "" empty
reject dual "$boot3" missing
reject dual "$dual
$boot4" surplus
reject dual "$boot3
$(dual_row 3 4)" duplicate-boot
reject dual "$boot3
$(dual_row 4 3)" duplicate-trace
reject dual "${dual/$commit/other}" wrong-commit
reject dual "${dual/11,/12,}" wrong-usage
reject dual "${dual/0000000000000002/0000000000000001}" duplicate-span
reject dual "$dual
DUAL_READBACK malformed" invalid-json

# Validate the actual response contract separately from the sanitized workflow output.
rows='{"data":[
  {"traceId":"t","id":"g","parentObservationId":"r","type":"GENERATION",
   "model":"gpt-4o-mini","usageDetails":{"input":11,"output":7,"total":18}},
  {"traceId":"t","id":"r","parentObservationId":null,"type":"SPAN"}],
  "meta":{"cursor":null}}'
validate_rows() {
    jq -e --arg trace t --arg root r --arg generation g -f dual-observations.jq >/dev/null
}
validate_rows <<<"$rows"
jq '.data |= reverse | .data[1] |= (.providedModelName = .model | .inputUsage = 11 |
    .outputUsage = 7 | del(.model, .usageDetails))' <<<"$rows" | validate_rows
for mutation in '.data |= .[0:1]' '.data += [.data[0]]' '.data[0].traceId = "other"' \
    '.data[0].id = "other"' '.data[0].parentObservationId = "orphan"' \
    '.data[1].parentObservationId = "g"' '.data[0].type = "SPAN"' \
    '.data[0].usageDetails.input = 22' '.data[0].usageDetails.output = 14' \
    '.data[0].usageDetails.total = 36' '.data[0].model = "other"' \
    '.data[1].metadata = {"account":"private-fixture-account"}' '.meta.cursor = "more"'; do
    if jq "$mutation" <<<"$rows" | validate_rows; then
        echo "Unexpectedly accepted observation mutation $mutation" >&2
        exit 1
    fi
done
echo "Rich and dual read-back evidence fixtures passed."
