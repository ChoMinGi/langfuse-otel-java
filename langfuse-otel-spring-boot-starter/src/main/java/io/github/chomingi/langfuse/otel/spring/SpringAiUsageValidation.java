package io.github.chomingi.langfuse.otel.spring;

import io.github.chomingi.langfuse.otel.LangfuseAttributes;
import io.micrometer.observation.Observation;
import io.opentelemetry.api.trace.Span;
import org.springframework.ai.chat.metadata.EmptyUsage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.observation.ChatModelObservationContext;

import java.time.Instant;

/** One bounded, content-free snapshot per native model observation. No trace-wide deltas. */
final class SpringAiUsageValidation {
    private static final String PREFIX = "spring_ai.langfuse.";
    private static final String USAGE = PREFIX + "usage.";
    private static final String PROVIDER = PREFIX + "provider.";

    record Counts(Integer input, Integer output, Integer total, Integer cached, Integer reasoning) {
        boolean complete() {
            return ModelUsageDetails.count(input) && ModelUsageDetails.count(output)
                    && ModelUsageDetails.count(total) && (long) input + output == total;
        }

        String compare(Usage observed) {
            if (observed == null || observed instanceof EmptyUsage
                    || !ModelUsageDetails.count(observed.getPromptTokens())
                    || !ModelUsageDetails.count(observed.getCompletionTokens())
                    || !ModelUsageDetails.count(observed.getTotalTokens())) return "unverified";
            return input.equals(observed.getPromptTokens()) && output.equals(observed.getCompletionTokens())
                    && total.equals(observed.getTotalTokens()) ? "matched" : "mismatch";
        }
    }

    private int attempts;
    private int failures;
    private int completions;
    private int reports;
    private Counts counts;
    private Instant firstText;
    private boolean streaming;
    private boolean cancelled;
    private boolean closed;

    static SpringAiUsageValidation from(Observation observation) {
        return observation == null ? null : observation.getContext().get(SpringAiUsageValidation.class);
    }

    synchronized void begin() {
        if (!closed) attempts++;
    }

    synchronized void beginStream() {
        if (closed) return;
        streaming = true;
        attempts++;
    }

    synchronized void failed() {
        if (!closed) failures++;
    }

    synchronized void complete() {
        if (!closed) completions++;
    }

    synchronized void cancel() {
        if (!closed) cancelled = true;
    }

    synchronized void usage(Counts report) {
        if (closed) return;
        reports++;
        if (reports == 1) counts = report;
    }

    synchronized boolean waitingForText() {
        return !closed && firstText == null;
    }

    synchronized void text() {
        if (!closed && firstText == null) firstText = Instant.now();
    }

    // True means the native usage keys have been handled, including explicit omission.
    synchronized boolean finish(Observation.Context context, Span span, Usage observed) {
        closed = true;
        if (attempts == 0) {
            unverified(span, "no_provider_observation");
            return false;
        }
        span.setAttribute(PROVIDER + "attempts", (long) attempts);
        span.setAttribute(PROVIDER + "failed_attempts", (long) failures);
        if (firstText != null && attempts == 1) {
            span.setAttribute(LangfuseAttributes.OBSERVATION_COMPLETION_START_TIME, firstText.toString());
        }
        // The native observation stops in doFinally. On a downstream cancel, flatMap
        // may still be forwarding cancellation upstream. A successful model terminal
        // cannot precede the API onComplete. Distinguish this case from direct cancel.
        if (streaming && attempts == 1 && !cancelled && failures == 0 && completions == 0
                && context.getError() == null && context instanceof ChatModelObservationContext chat
                && chat.getResponse() == null) {
            cancelled = true;
            span.setAttribute(PROVIDER + "active_at_model_stop", true);
        }
        if (cancelled && context.getError() == null) {
            span.setAttribute(LangfuseAttributes.OBSERVATION_STATUS_MESSAGE, "cancelled");
        }
        if (observed != null && !(observed instanceof EmptyUsage) && ModelUsageDetails.count(observed.getTotalTokens())) {
            span.setAttribute(USAGE + "observed_total_tokens", observed.getTotalTokens().longValue());
        }
        // Remove both sets before the tracing bridge tags the span. A missing provider
        // report can otherwise be replaced by a previous round's cumulative usage.
        for (String key : new String[]{LangfuseAttributes.GEN_AI_USAGE_INPUT_TOKENS,
                LangfuseAttributes.GEN_AI_USAGE_OUTPUT_TOKENS, LangfuseAttributes.GEN_AI_USAGE_TOTAL_TOKENS,
                LangfuseAttributes.OBSERVATION_USAGE_DETAILS}) {
            context.removeHighCardinalityKeyValues(key);
            context.removeLowCardinalityKeyValues(key);
        }
        if (context.getError() != null || cancelled || completions == 0) {
            unverified(span, context.getError() != null ? "error" : cancelled ? "cancelled" : "incomplete");
        } else if (completions != 1 || attempts != failures + 1 || reports > 1 || (streaming && attempts > 1)) {
            unverified(span, "ambiguous");
        } else if (counts == null || !counts.complete()) {
            unverified(span, counts == null ? "missing_usage" : "invalid_usage");
        } else {
            String validation = counts.compare(observed);
            span.setAttribute(USAGE + "validation", validation);
            if ("unverified".equals(validation)) span.setAttribute(USAGE + "reason", "missing_observation_usage");
            span.setAttribute(USAGE + "provider_total_tokens", counts.total().longValue());
            // Native Micrometer exports these tags as strings. Preserve its wire type.
            span.setAttribute(LangfuseAttributes.GEN_AI_USAGE_INPUT_TOKENS, counts.input().toString());
            span.setAttribute(LangfuseAttributes.GEN_AI_USAGE_OUTPUT_TOKENS, counts.output().toString());
            span.setAttribute(LangfuseAttributes.GEN_AI_USAGE_TOTAL_TOKENS, counts.total().toString());
            span.setAttribute(LangfuseAttributes.OBSERVATION_USAGE_DETAILS, ModelUsageDetails.encode(
                    counts.input(), counts.output(), counts.total(), counts.cached(), counts.reasoning()));
        }
        return true;
    }

    private static void unverified(Span span, String reason) {
        span.setAttribute(USAGE + "validation", "unverified");
        span.setAttribute(USAGE + "reason", reason);
    }
}
