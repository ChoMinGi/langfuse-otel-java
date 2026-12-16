package io.github.chomingi.langfuse.otel.spring;

import io.github.chomingi.langfuse.otel.ContentCapturePolicy;
import io.github.chomingi.langfuse.otel.LangfuseOtel;
import io.micrometer.common.KeyValue;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.tracing.otel.bridge.OtelCurrentTraceContext;
import io.micrometer.tracing.otel.bridge.OtelTracer;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.observation.EmbeddingModelObservationContext;
import org.springframework.ai.image.ImagePrompt;
import org.springframework.ai.image.observation.ImageModelObservationContext;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class SpringAiNativeObservationHandlerTest {

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void modelAndToolContentCannotBypassExistingCapturePolicy(boolean capture) {
        InMemorySpanExporter exporter = InMemorySpanExporter.create();
        try (SdkTracerProvider provider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()) {
            var sdk = OpenTelemetrySdk.builder().setTracerProvider(provider).build();
            var tracer = new OtelTracer(sdk.getTracer("native"), new OtelCurrentTraceContext(), event -> {});
            var policy = ContentCapturePolicy.builder().captureInput(capture).captureOutput(capture)
                    .redactor((type, text) -> text.contains("drop") ? null : "masked").maxLength(4).build();
            try (LangfuseOtel langfuse = LangfuseOtel.externalBuilder(sdk).contentCapturePolicy(policy).build()) {
                ObservationRegistry registry = ObservationRegistry.create();
                registry.observationConfig().observationHandler(new SpringAiNativeObservationHandler(tracer, langfuse, false));

                var tool = ToolCallingObservationContext.builder()
                        .toolDefinition(mock(ToolDefinition.class)).toolMetadata(mock(ToolMetadata.class))
                        .toolCallArguments("sensitive argument").toolCallResult("drop response").build();
                var embedding = EmbeddingModelObservationContext.builder().provider("fixture")
                        .embeddingRequest(new EmbeddingRequest(List.of("sensitive embedding"), null)).build();
                var image = ImageModelObservationContext.builder().provider("fixture")
                        .imagePrompt(new ImagePrompt("sensitive image")).build();
                for (Observation.Context context : List.of(tool, embedding, image)) {
                    context.addHighCardinalityKeyValue(KeyValue.of("gen_ai.prompt", "sensitive bypass"));
                    context.addLowCardinalityKeyValue(KeyValue.of("gen_ai.tool.call.result", "sensitive bypass"));
                    Observation.createNotStarted("spring.ai.fixture", () -> context, registry).observe(() -> {});
                }

                List<SpanData> spans = exporter.getFinishedSpanItems();
                assertThat(spans).hasSize(3);
                assertThat(spans).extracting(span -> span.getAttributes().get(
                        AttributeKey.stringKey("langfuse.observation.type"))).containsExactly("tool", "generation", "generation");
                for (SpanData span : spans) {
                    assertThat(span.getAttributes().get(AttributeKey.stringKey("langfuse.observation.input")))
                            .isEqualTo(capture ? "mask" : null);
                    assertThat(span.getAttributes().get(AttributeKey.stringKey("langfuse.observation.output"))).isNull();
                    assertThat(span.getAttributes().toString()).doesNotContain("sensitive", "drop response");
                }
            }
        }
    }
}
