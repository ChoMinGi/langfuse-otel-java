# Read the current runner's version headings and the Java test's fixed-format lines.
# Other modes are separate controls and must not satisfy the native-rich gate.
def heading:
  "^Checking native model telemetry and conversation metadata \\(Spring AI (?<version>1\\.0\\.9|1\\.1\\.8)\\)\\.\\.\\.$";
def rich:
  "^P1_RICH_EVIDENCE mode=native-rich traceId=(?<id>[0-9a-f]{32}) spans=4 rawConversationMetadata=false chatTokens=1500$";

reduce inputs as $line ({versions: [], rows: []};
  if $line | startswith("Checking native model telemetry and conversation metadata") then
    if $line | test(heading) then .versions += [($line | capture(heading).version)]
    else error("Unexpected Spring AI version heading") end
  elif $line | startswith("P1_RICH_EVIDENCE mode=native-rich") then
    if (.versions == []) or ($line | test(rich) | not) then
      error("Malformed or unattributed native-rich evidence")
    else
      ($line | capture(rich).id) as $id |
      if $id == "00000000000000000000000000000000" then error("Invalid Rich trace ID") else
        .rows += [{springAi: .versions[-1], mode: "native-rich", traceId: $id,
                   spans: 4, rawConversationMetadata: false, chatTokens: 1500}]
      end
    end
  else . end
)
| if (.versions | sort) != ["1.0.9", "1.1.8"]
    or (.rows | map(.springAi) | sort) != ["1.0.9", "1.0.9", "1.1.8", "1.1.8"]
    or (.rows | unique_by(.traceId) | length) != 4
  then error("Expected two distinct native-rich traces per Spring AI version (four in total)")
  else .rows[] end
