package io.github.chomingi.langfuse.otel.spring.boot4;

import io.github.chomingi.langfuse.otel.LangfuseAttributes;
import io.micrometer.common.KeyValue;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;

class StandaloneObservationHandlerTest {

    private final InMemorySpanExporter exporter = InMemorySpanExporter.create();
    private final SdkTracerProvider provider = SdkTracerProvider.builder()
            .setSampler(Sampler.alwaysOn())
            .addSpanProcessor(SimpleSpanProcessor.create(exporter))
            .build();
    private final StandaloneObservationHandler handler =
            new StandaloneObservationHandler(provider.get("test"), Set.of("approved"));

    @AfterEach
    void close() {
        provider.close();
    }

    @Test
    void keepsUnsampledParentAndNeverReplacesHostScope() {
        var parent = Span.wrap(SpanContext.create("a".repeat(32), "b".repeat(16),
                TraceFlags.getDefault(), TraceState.builder().put("vendor", "private").build()));
        var registry = ObservationRegistry.create();
        registry.observationConfig().observationHandler(handler);
        try (var ignored = parent.makeCurrent()) {
            var observation = Observation.createNotStarted("gen_ai.client.operation", registry)
                    .lowCardinalityKeyValue("gen_ai.operation.name", "chat")
                    .lowCardinalityKeyValue("gen_ai.request.model", "approved")
                    .highCardinalityKeyValue("gen_ai.input.messages", "private")
                    .start();
            assertSame(parent, Span.current());
            observation.highCardinalityKeyValue("gen_ai.usage.input_tokens", "12")
                    .highCardinalityKeyValue("gen_ai.usage.output_tokens", "4")
                    .highCardinalityKeyValue("gen_ai.usage.total_tokens", "16")
                    .highCardinalityKeyValue("gen_ai.response.model", "private");
            CompletableFuture.runAsync(observation::stop).join();
            assertSame(parent, Span.current());
            assertEquals("private", Span.current().getSpanContext().getTraceState().get("vendor"));
        }
        assertEquals(1, exporter.getFinishedSpanItems().size());
        var span = exporter.getFinishedSpanItems().get(0);
        assertEquals(parent.getSpanContext().getTraceId(), span.getTraceId());
        assertEquals(parent.getSpanContext().getSpanId(), span.getParentSpanId());
        assertTrue(span.getSpanContext().isSampled());
        assertTrue(span.getSpanContext().getTraceState().isEmpty());
        assertTrue(span.getParentSpanContext().getTraceState().isEmpty());
        assertEquals("chat", span.getName());
        assertEquals("generation", span.getAttributes().get(AttributeKey.stringKey(LangfuseAttributes.OBSERVATION_TYPE)));
        assertEquals("approved", span.getAttributes().get(AttributeKey.stringKey("gen_ai.request.model")));
        assertEquals(12L, span.getAttributes().get(AttributeKey.longKey("gen_ai.usage.input_tokens")));
        assertEquals(4L, span.getAttributes().get(AttributeKey.longKey("gen_ai.usage.output_tokens")));
        assertEquals(16L, span.getAttributes().get(AttributeKey.longKey("gen_ai.usage.total_tokens")));
        assertEquals(6, span.getAttributes().size());
    }

    @Test
    void canonicalCountsWinOverAliasesAndErrorsHaveNoPayload() {
        var context = new Observation.Context();
        context.setName("gen_ai.client.operation.duration");
        context.addLowCardinalityKeyValue(KeyValue.of("gen_ai.operation.name", "chat"));
        assertTrue(handler.supportsContext(context));
        handler.onStart(context);
        handler.onStart(context);
        context.setError(new IllegalArgumentException("private"));
        context.addHighCardinalityKeyValue(KeyValue.of("gen_ai.usage.input_tokens", "7"));
        context.addHighCardinalityKeyValue(KeyValue.of("input_tokens", "123"));
        context.addHighCardinalityKeyValue(KeyValue.of("output_tokens", "0"));
        context.addHighCardinalityKeyValue(KeyValue.of("total_tokens", "9223372036854775808"));
        handler.onStop(context);
        handler.onStop(context);
        assertEquals(1, exporter.getFinishedSpanItems().size());
        var span = exporter.getFinishedSpanItems().get(0);
        assertEquals(StatusCode.ERROR, span.getStatus().getStatusCode());
        assertEquals("", span.getStatus().getDescription());
        assertTrue(span.getEvents().isEmpty());
        assertEquals(7L, span.getAttributes().get(AttributeKey.longKey("gen_ai.usage.input_tokens")));
        assertEquals(0L, span.getAttributes().get(AttributeKey.longKey("gen_ai.usage.output_tokens")));
        assertEquals(4, span.getAttributes().size());
        assertEquals("123", context.getHighCardinalityKeyValue("input_tokens").getValue());
    }

    @Test
    void rejectsNegativeAndNonNumericCountsWithoutDiscardingEmbedding() {
        var context = new Observation.Context();
        context.setName("gen_ai.client.operation");
        context.addLowCardinalityKeyValue(KeyValue.of("gen_ai.operation.name", "embeddings"));
        context.addHighCardinalityKeyValue(KeyValue.of("input_tokens", "-1"));
        context.addHighCardinalityKeyValue(KeyValue.of("total_tokens", "private"));
        handler.onStart(context);
        handler.onStop(context);
        var span = exporter.getFinishedSpanItems().get(0);
        assertEquals("embedding", span.getAttributes().get(AttributeKey.stringKey(LangfuseAttributes.OBSERVATION_TYPE)));
        assertEquals(2, span.getAttributes().size());
    }

    @Test
    void ignoresOtherOperationsAndNoopOrExternalClients() {
        var context = new Observation.Context();
        context.setName("http.server.requests");
        assertFalse(handler.supportsContext(context));
        context.setName("gen_ai.client.operation");
        assertFalse(new StandaloneObservationHandler(null, Set.of()).supportsContext(context));
        context.addLowCardinalityKeyValue(KeyValue.of("gen_ai.operation.name", "private"));
        handler.onStart(context);
        handler.onStop(context);
        assertTrue(exporter.getFinishedSpanItems().isEmpty());
    }
}
