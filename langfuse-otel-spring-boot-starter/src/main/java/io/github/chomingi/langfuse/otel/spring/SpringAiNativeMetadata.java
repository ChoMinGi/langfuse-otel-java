package io.github.chomingi.langfuse.otel.spring;

import io.github.chomingi.langfuse.otel.LangfuseContext;
import io.micrometer.observation.Observation;
import io.micrometer.tracing.handler.DefaultTracingObservationHandler;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.ReadableSpan;

/** Applies Langfuse metadata from the context Micrometer selected for a native span. */
final class SpringAiNativeMetadata {

    private SpringAiNativeMetadata() {}

    static void apply(DefaultTracingObservationHandler handler, Observation.Context observation, Span span) {
        if (!span.isRecording()) return;
        // A valid caller span can still be an unrelated trace or a sibling of the chosen parent.
        if (span instanceof ReadableSpan readable
                && readable.getParentSpanContext().equals(Span.current().getSpanContext())) {
            // The application can install metadata after it has opened the parent scope.
            LangfuseContext.applyFrom(span, Context.current());
            return;
        }
        // With a detached parent the bridge already restored the caller after starting this child.
        // Temporarily recover the child's captured context. Re-wrapping its span in the caller's
        // context would retain unrelated metadata from the calling thread.
        var child = handler.getRequiredSpan(observation);
        try (var ignored = handler.getTracer().currentTraceContext().newScope(child.context())) {
            if (span.getSpanContext().equals(Span.current().getSpanContext())) {
                LangfuseContext.applyFrom(span, Context.current());
            }
        } catch (Throwable failure) {
            // Omit metadata on propagation failure. Do not fall back to the caller.
            InstrumentationFailureSupport.rethrowIfFatal(failure);
        }
    }
}
