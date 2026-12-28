package io.github.chomingi.langfuse.otel.spring;

import io.github.chomingi.langfuse.otel.LangfuseAttributes;
import io.opentelemetry.api.trace.Span;

import java.util.StringJoiner;

/** Encodes exclusive Langfuse buckets for APIs known to report inclusive base counts. */
final class ModelUsageDetails {

    private ModelUsageDetails() {}

    static String encode(Integer input, Integer output, Integer total, Integer cached, Integer reasoning) {
        // Do not trust breakdowns from a response whose enclosing counters disagree.
        if (count(input) && count(output) && count(total) && (long) input + output != total) {
            cached = null;
            reasoning = null;
        }
        cached = subset(cached, input);
        reasoning = subset(reasoning, output);
        var json = new StringJoiner(",", "{", "}");
        add(json, "input", cached == null ? input : Integer.valueOf(input - cached));
        add(json, "output", reasoning == null ? output : Integer.valueOf(output - reasoning));
        add(json, "total", total);
        add(json, "input_cached_tokens", cached);
        add(json, "output_reasoning_tokens", reasoning);
        return json.length() > 2 ? json.toString() : null;
    }

    private static Integer subset(Integer detail, Integer enclosing) {
        return count(detail) && count(enclosing) && detail <= enclosing ? detail : null;
    }

    static void recordCounts(Span span, Integer input, Integer output, Integer total) {
        if (count(input)) span.setAttribute(LangfuseAttributes.GEN_AI_USAGE_INPUT_TOKENS, input.longValue());
        if (count(output)) span.setAttribute(LangfuseAttributes.GEN_AI_USAGE_OUTPUT_TOKENS, output.longValue());
        if (count(total)) span.setAttribute(LangfuseAttributes.GEN_AI_USAGE_TOTAL_TOKENS, total.longValue());
    }

    static boolean count(Integer value) {
        return value != null && value >= 0;
    }

    private static void add(StringJoiner json, String key, Integer value) {
        if (count(value)) {
            json.add("\"" + key + "\":" + value);
        }
    }
}
