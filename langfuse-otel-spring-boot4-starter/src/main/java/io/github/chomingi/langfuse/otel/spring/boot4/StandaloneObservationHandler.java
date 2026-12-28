package io.github.chomingi.langfuse.otel.spring.boot4;

import io.github.chomingi.langfuse.otel.LangfuseAttributes;
import io.micrometer.common.KeyValue;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;

import java.util.Set;

/**
 * Capture native model observations on the independent SDK. The span inherits the
 * current OTel parent but never enters scope, so it cannot reparent host spans.
 * Keep the handle on the observation for callbacks that finish on another thread.
 */
final class StandaloneObservationHandler implements ObservationHandler<Observation.Context> {

    private final Object spanKey = new Object();
    private final Tracer tracer;
    private final Set<String> allowedModels;

    StandaloneObservationHandler(Tracer tracer, Set<String> allowedModels) {
        this.tracer = tracer;
        this.allowedModels = Set.copyOf(allowedModels);
    }

    @Override
    public boolean supportsContext(Observation.Context context) {
        // Convention-based observations select handlers before setting the name or tags.
        // The AI libraries are optional and need never be loaded by the starter.
        return tracer != null && (modelOperation(context) != null
                || "gen_ai.client.operation".equals(context.getName())
                || "gen_ai.client.operation.duration".equals(context.getName()));
    }

    private static String modelOperation(Observation.Context context) {
        return switch (context.getClass().getName()) {
            case "org.springframework.ai.chat.observation.ChatModelObservationContext",
                 "dev.langchain4j.observation.context.ChatModelObservationContext" -> "chat";
            case "org.springframework.ai.embedding.observation.EmbeddingModelObservationContext" -> "embeddings";
            default -> null;
        };
    }

    @Override
    public void onStart(Observation.Context context) {
        if (tracer == null || context.get(spanKey) != null) return;
        String operation = modelOperation(context);
        if (operation == null) {
            operation = value(context, LangfuseAttributes.GEN_AI_OPERATION_NAME);
            if (!"chat".equals(operation) && !"embeddings".equals(operation) && !"embedding".equals(operation)) return;
        }
        Span span = tracer.spanBuilder(operation)
                .setParent(parentContext())
                .setSpanKind(SpanKind.CLIENT)
                .setAttribute(LangfuseAttributes.GEN_AI_OPERATION_NAME, operation)
                .setAttribute(LangfuseAttributes.OBSERVATION_TYPE, "chat".equals(operation) ? "generation" : "embedding")
                .startSpan();
        context.put(spanKey, span);
    }

    private static Context parentContext() {
        Context current = Context.current();
        SpanContext parent = Span.fromContext(current).getSpanContext();
        if (!parent.isValid() || parent.getTraceState().isEmpty()) return current;
        // Only carry the correlation identifiers across the exporter boundary.
        SpanContext clean = parent.isRemote()
                ? SpanContext.createFromRemoteParent(parent.getTraceId(), parent.getSpanId(),
                        parent.getTraceFlags(), TraceState.getDefault())
                : SpanContext.create(parent.getTraceId(), parent.getSpanId(),
                        parent.getTraceFlags(), TraceState.getDefault());
        return current.with(Span.wrap(clean));
    }

    @Override
    public void onStop(Observation.Context context) {
        if (!(context.remove(spanKey) instanceof Span span)) return;
        try {
            if (context.getError() != null) span.setStatus(StatusCode.ERROR);
            copyModel(context, span, LangfuseAttributes.GEN_AI_REQUEST_MODEL);
            copyModel(context, span, LangfuseAttributes.GEN_AI_RESPONSE_MODEL);
            copyCount(context, span, "input_tokens");
            copyCount(context, span, "output_tokens");
            copyCount(context, span, "total_tokens");
        } finally {
            span.end();
        }
    }

    private void copyModel(Observation.Context context, Span span, String key) {
        String model = value(context, key);
        if (model != null && !model.isBlank() && allowedModels.contains(model)) span.setAttribute(key, model);
    }

    private static void copyCount(Observation.Context context, Span span, String suffix) {
        String key = "gen_ai.usage." + suffix;
        String text = value(context, key);
        // LangChain4j can supply unprefixed counts. Each count has one canonical destination.
        if (text == null) text = value(context, suffix);
        if (text == null || text.isEmpty() || text.length() > 19) return;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) < '0' || text.charAt(i) > '9') return;
        }
        try {
            span.setAttribute(key, Long.parseLong(text));
        } catch (NumberFormatException overflow) {
            // Out-of-range telemetry must not fail the model call.
        }
    }

    private static String value(Observation.Context context, String key) {
        KeyValue tag = context.getLowCardinalityKeyValue(key);
        if (tag == null) tag = context.getHighCardinalityKeyValue(key);
        return tag == null ? null : tag.getValue();
    }
}
