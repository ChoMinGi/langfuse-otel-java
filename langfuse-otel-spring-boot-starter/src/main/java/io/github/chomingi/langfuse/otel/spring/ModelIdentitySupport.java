package io.github.chomingi.langfuse.otel.spring;

import io.github.chomingi.langfuse.otel.LangfuseAttributes;
import io.opentelemetry.api.trace.Span;

final class ModelIdentitySupport {

    private ModelIdentitySupport() {}

    static void recordResponse(Span span, String model) {
        if (model != null && !model.isBlank()) {
            span.setAttribute(LangfuseAttributes.GEN_AI_RESPONSE_MODEL, model);
            span.setAttribute(LangfuseAttributes.OBSERVATION_MODEL, model);
        }
    }
}
