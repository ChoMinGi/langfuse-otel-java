package io.github.chomingi.langfuse.otel.spring;

import io.github.chomingi.langfuse.otel.LangfuseAttributes;
import io.github.chomingi.langfuse.otel.LangfuseOtel;
import io.micrometer.observation.Observation;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.handler.DefaultTracingObservationHandler;
import io.micrometer.tracing.handler.TracingObservationHandler;
import io.micrometer.tracing.otel.bridge.OtelSpan;
import io.opentelemetry.api.trace.Span;
import org.springframework.ai.chat.client.advisor.observation.AdvisorObservationContext;
import org.springframework.ai.chat.client.observation.ChatClientObservationContext;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.observation.VectorStoreObservationContext;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;

import java.util.LinkedHashMap;
import java.util.Map;

/** Optional, disjoint native tracing handlers. Boot still creates exactly one span per observation. */
final class SpringAiNativeRagConfiguration {

    private SpringAiNativeRagConfiguration() {
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "org.springframework.ai.vectorstore.observation.VectorStoreObservationContext")
    static class VectorStoreConfiguration {
        @Bean
        @Order(Ordered.HIGHEST_PRECEDENCE)
        TracingObservationHandler<Observation.Context> langfuseSpringAiVectorObservationHandler(
                Tracer tracer, LangfuseOtel langfuse) {
            return new VectorStoreHandler(tracer, langfuse);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = {"org.springframework.ai.chat.client.observation.ChatClientObservationContext",
            "org.springframework.ai.chat.client.advisor.observation.AdvisorObservationContext"})
    static class ChatClientConfiguration {
        @Bean
        @Order(Ordered.HIGHEST_PRECEDENCE)
        TracingObservationHandler<Observation.Context> langfuseSpringAiRagBoundaryHandler(
                Tracer tracer, LangfuseOtel langfuse) {
            return new PolicyTracingHandler(tracer, langfuse) {
                @Override
                public boolean supportsContext(Observation.Context context) {
                    return context instanceof ChatClientObservationContext
                            || context instanceof AdvisorObservationContext;
                }

                @Override
                public void onStop(Observation.Context context) {
                    // The conversation value also drives ChatMemory. Remove only its telemetry projection.
                    if (context instanceof ChatClientObservationContext) {
                        String key = "spring.ai.chat.client.conversation.id";
                        context.removeHighCardinalityKeyValues(key);
                        context.removeLowCardinalityKeyValues(key);
                    }
                    super.onStop(context);
                }
            };
        }
    }

    private abstract static class PolicyTracingHandler extends DefaultTracingObservationHandler {
        final LangfuseOtel langfuse;

        PolicyTracingHandler(Tracer tracer, LangfuseOtel langfuse) {
            super(tracer);
            this.langfuse = langfuse;
        }

        @Override
        public void onError(Observation.Context context) {
            // The same error can propagate through Advisor and ChatClient. Never export it unredacted there.
            langfuse.recordException(span(context), context.getError());
        }

        final Span span(Observation.Context context) {
            return OtelSpan.toOtel(getRequiredSpan(context));
        }
    }

    private static final class VectorStoreHandler extends PolicyTracingHandler {
        private static final String[] RAW_KEYS = {"db.vector.query.content", "db.vector.query.filter",
            "db.vector.query.response.documents", "db.query.text", "db.statement",
            LangfuseAttributes.OBSERVATION_INPUT, LangfuseAttributes.OBSERVATION_OUTPUT};

        VectorStoreHandler(Tracer tracer, LangfuseOtel langfuse) {
            super(tracer, langfuse);
        }

        @Override
        public boolean supportsContext(Observation.Context context) {
            return context instanceof VectorStoreObservationContext;
        }

        @Override
        public void onStart(Observation.Context context) {
            super.onStart(context);
            if (context instanceof VectorStoreObservationContext store && isQuery(store)) {
                Span span = span(context);
                SpringAiNativeMetadata.apply(this, context, span);
                span.setAttribute(LangfuseAttributes.OBSERVATION_TYPE, "retriever");
            }
        }

        @Override
        public void onStop(Observation.Context context) {
            try {
                // Micrometer has already materialized the convention keys, but not yet tagged its span.
                context.removeHighCardinalityKeyValues(RAW_KEYS);
                context.removeLowCardinalityKeyValues(RAW_KEYS);
                if (context instanceof VectorStoreObservationContext store && isQuery(store)) {
                    var span = span(context);
                    if (!span.isRecording()) return;
                    if (langfuse.getContentCapturePolicy().isInputCaptureEnabled()) {
                        var request = store.getQueryRequest();
                        if (request != null) langfuse.recordInput(span, request.getQuery());
                    }
                    var results = store.getQueryResponse();
                    if (context.getError() == null && results != null) {
                        span.setAttribute("spring_ai.langfuse.retrieval.result_count", (long) results.size());
                        if (langfuse.getContentCapturePolicy().isOutputCaptureEnabled()) {
                            langfuse.recordOutput(span, results.stream().map(VectorStoreHandler::document).toList());
                        }
                    }
                }
            } catch (Throwable failure) {
                InstrumentationFailureSupport.rethrowIfFatal(failure);
            } finally {
                super.onStop(context);
            }
        }

        private static boolean isQuery(VectorStoreObservationContext context) {
            return VectorStoreObservationContext.Operation.QUERY.value().equals(context.getOperationName());
        }

        private static Map<String, Object> document(Document document) {
            var projected = new LinkedHashMap<String, Object>();
            projected.put("id", document.getId());
            if (document.getText() != null) {
                projected.put("text", document.getText());
            }
            Double score = document.getScore();
            if (score != null && Double.isFinite(score)) {
                projected.put("score", score);
            }
            // Arbitrary metadata, filter expressions and embeddings are not captured even with opt-in.
            return projected;
        }
    }
}
