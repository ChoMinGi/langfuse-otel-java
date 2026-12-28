# Emit only the documented synthetic fields, after both applications have passed.
def valid_id($width):
  type == "string" and length == $width and test("^[0-9a-f]+$") and test("[1-9a-f]");
[inputs | select(startswith("DUAL_READBACK ")) |
  try (ltrimstr("DUAL_READBACK ") | fromjson) catch error("Malformed DUAL_READBACK JSON")]
| if (map(.bootMajor) | sort) == [3, 4]
    and (unique_by(.traceId) | length) == 2
    and all(.[];
      .commit == $commit and (.traceId | valid_id(32))
      and (.rootId | valid_id(16)) and (.generationId | valid_id(16))
      and .rootId != .generationId and .inputTokens == 11 and .outputTokens == 7)
  then .[] | {bootMajor, commit, traceId, rootId, generationId, inputTokens, outputTokens}
  else error("Expected one valid read-back per Boot version for the checked-out commit") end
