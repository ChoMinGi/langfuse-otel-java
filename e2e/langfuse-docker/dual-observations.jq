# Match the application's actual IDs even when both batches arrive in the opposite order.
(.data | type == "array" and length == 2) and (.meta.cursor == null) and
($root != $generation) and all(.data[]; .traceId == $trace) and
(.data | tostring | contains("private-fixture-") | not) and
any(.data[]; .id == $root and .type == "SPAN" and .parentObservationId == null) and
any(.data[];
    .id == $generation and .type == "GENERATION" and .parentObservationId == $root and
    (.model // .providedModelName) == "gpt-4o-mini" and
    (.usageDetails.input // .inputUsage) == 11 and (.usageDetails.output // .outputUsage) == 7 and
    ((.usageDetails.total // .totalUsage) as $total | $total == null or $total == 18))
