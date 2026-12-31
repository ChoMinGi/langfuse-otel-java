package io.github.chomingi.langfuse.otel.spring;

import io.github.chomingi.langfuse.otel.LangfuseAttributes;
import io.github.chomingi.langfuse.otel.LangfuseContext;
import io.github.chomingi.langfuse.otel.LangfuseOtel;
import io.github.chomingi.langfuse.otel.LangfuseTraceContext;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.tracing.handler.DefaultTracingObservationHandler;
import io.micrometer.tracing.handler.TracingObservationHandler.TracingContext;
import io.micrometer.tracing.otel.bridge.OtelCurrentTraceContext;
import io.micrometer.tracing.otel.bridge.OtelTracer;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.testing.junit5.OpenTelemetryExtension;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.vectorstore.observation.VectorStoreObservationContext;

import static org.assertj.core.api.Assertions.assertThat;

class SpringAiNativeParentIsolationTest {

    @RegisterExtension
    static final OpenTelemetryExtension otel = OpenTelemetryExtension.create();

    enum Kind { CHAT, RETRIEVAL }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void detachedParentKeepsItsMetadataInsteadOfTakingTheCallers(Kind kind) {
        verify(kind, "parent", false, "parent");
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void unlabeledDetachedParentDoesNotInheritTheCallersMetadata(Kind kind) {
        verify(kind, null, false, null);
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void metadataInstalledInsideAnActiveParentRemainsVisible(Kind kind) {
        verify(kind, null, true, "caller");
    }

    private static void verify(Kind kind, String original, boolean active, String expected) {
        var tracer = new OtelTracer(otel.getOpenTelemetry().getTracer("isolation"),
                new OtelCurrentTraceContext(), event -> {});
        try (var langfuse = LangfuseOtel.externalBuilder(otel.getOpenTelemetry()).build()) {
            var registry = registry(tracer, langfuse);
            Observation parent;
            try (var scope = original == null ? Scope.noop() : metadata(original)) {
                parent = Observation.start("request", registry);
            }
            try (var parentScope = active ? parent.openScope() : null;
                    var caller = metadata("caller")) {
                var before = Span.current().getSpanContext();
                assertThat(before.isValid()).isEqualTo(active);
                var child = childContext(kind);
                Observation.createNotStarted("child", () -> child, registry).parentObservation(parent).start().stop();
                assertThat(Span.current().getSpanContext()).isEqualTo(before);
                assertThat(LangfuseContext.getUserId()).isEqualTo("caller");
            } finally {
                parent.stop();
            }

            assertThat(otel.getSpans()).hasSize(2);
            var child = otel.getSpans().get(0);
            var root = otel.getSpans().get(1);
            assertThat(child.getParentSpanId()).isEqualTo(root.getSpanId());
            assertThat(child.getTraceId()).isEqualTo(root.getTraceId());
            assertMetadata(child.getAttributes(), expected);
        }
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void ambientSpanChosenByMicrometerKeepsItsOwnMetadata(Kind kind) {
        verifyCompetingParents(kind, false, false);
        verifyCompetingParents(kind, true, false);
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void preselectedParentWinsOverAnUnrelatedAmbientSpan(Kind kind) {
        verifyCompetingParents(kind, false, true);
        verifyCompetingParents(kind, true, true);
    }

    private static void verifyCompetingParents(Kind kind, boolean siblings, boolean preselected) {
        var sdk = otel.getOpenTelemetry().getTracer("competing-parents");
        var tracer = new OtelTracer(sdk, new OtelCurrentTraceContext(), event -> {});
        var common = sdk.spanBuilder("common").startSpan();
        int offset = otel.getSpans().size();
        try (var langfuse = LangfuseOtel.externalBuilder(otel.getOpenTelemetry()).build();
                var rootScope = siblings ? common.makeCurrent() : Scope.noop()) {
            var registry = registry(tracer, langfuse);
            Observation parent;
            try (var ignored = metadata("parent")) {
                parent = Observation.start("parent", registry);
            }
            var ambient = sdk.spanBuilder("ambient").startSpan();
            TracingContext trace = parent.getContextView().get(TracingContext.class);
            var explicit = trace.getSpan();
            assertThat(explicit.context().traceId().equals(ambient.getSpanContext().getTraceId())).isEqualTo(siblings);
            try (var current = ambient.makeCurrent(); var caller = metadata("caller")) {
                Observation.Context child = childContext(kind);
                if (preselected) {
                    var selection = new TracingContext();
                    selection.setSpan(explicit);
                    child.put(TracingContext.class, selection);
                }
                Observation.createNotStarted("child", () -> child, registry).parentObservation(parent).start().stop();
                assertThat(Span.current().getSpanContext()).isEqualTo(ambient.getSpanContext());
                assertThat(LangfuseContext.getUserId()).isEqualTo("caller");
                var finished = otel.getSpans().get(offset);
                assertThat(finished.getTraceId()).isEqualTo(preselected
                        ? explicit.context().traceId() : ambient.getSpanContext().getTraceId());
                assertThat(finished.getParentSpanId()).isEqualTo(preselected
                        ? explicit.context().spanId() : ambient.getSpanContext().getSpanId());
                assertMetadata(finished.getAttributes(), preselected ? "parent" : "caller");
            } finally {
                ambient.end();
                parent.stop();
            }
        } finally {
            common.end();
        }
    }

    private static ObservationRegistry registry(OtelTracer tracer, LangfuseOtel langfuse) {
        var registry = ObservationRegistry.create();
        registry.observationConfig().observationHandler(new ObservationHandler.FirstMatchingCompositeObservationHandler(
                new SpringAiNativeObservationHandler(tracer, langfuse, false),
                new SpringAiNativeRagConfiguration.VectorStoreConfiguration()
                        .langfuseSpringAiVectorObservationHandler(tracer, langfuse),
                new DefaultTracingObservationHandler(tracer)));
        return registry;
    }

    private static Observation.Context childContext(Kind kind) {
        return kind == Kind.CHAT
                ? ChatModelObservationContext.builder().provider("fixture").prompt(new Prompt("hello")).build()
                : VectorStoreObservationContext.builder("fixture", VectorStoreObservationContext.Operation.QUERY).build();
    }

    private static void assertMetadata(Attributes attributes, String expected) {
        assertThat(attributes.get(AttributeKey.stringKey(LangfuseAttributes.TRACE_USER_ID))).isEqualTo(expected);
        assertThat(attributes.get(AttributeKey.stringKey(LangfuseAttributes.TRACE_SESSION_ID))).isEqualTo(expected);
        assertThat(attributes.get(AttributeKey.stringKey(LangfuseAttributes.TRACE_METADATA + ".tenant"))).isEqualTo(expected);
    }

    private static Scope metadata(String id) {
        return LangfuseContext.makeCurrent(LangfuseTraceContext.builder()
                .userId(id).sessionId(id).metadata("tenant", id).build());
    }
}
