package io.github.chomingi.langfuse.otel.spring;

import io.github.chomingi.langfuse.otel.LangfuseAttributes;
import io.github.chomingi.langfuse.otel.LangfuseOtel;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.tracing.otel.bridge.OtelCurrentTraceContext;
import io.micrometer.tracing.otel.bridge.OtelTracer;
import io.opentelemetry.sdk.testing.junit5.OpenTelemetryExtension;
import io.opentelemetry.sdk.trace.data.SpanData;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.metadata.EmptyUsage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.chat.prompt.Prompt;
import io.micrometer.common.KeyValue;
import io.micrometer.observation.Observation;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingOptions;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.ai.embedding.EmbeddingResponseMetadata;
import org.springframework.ai.embedding.observation.DefaultEmbeddingModelObservationConvention;
import org.springframework.ai.embedding.observation.EmbeddingModelObservationContext;
import org.springframework.ai.embedding.observation.EmbeddingModelObservationDocumentation;
import reactor.core.publisher.Flux;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SpringAiUsagePresenceTest {

    @RegisterExtension
    static final OpenTelemetryExtension otel = OpenTelemetryExtension.create();

    enum Counts {
        MISSING(new EmptyUsage(), null, null, null),
        PARTIAL(new DefaultUsage(-1, 3, -1), null, "3", null),
        ZERO(new DefaultUsage(0, 0, 0), "0", "0", "0"),
        POSITIVE(new DefaultUsage(5, 3, 8), "5", "3", "8");

        final Usage usage;
        final String input;
        final String output;
        final String total;

        Counts(Usage usage, String input, String output, String total) {
            this.usage = usage;
            this.input = input;
            this.output = output;
            this.total = total;
        }
    }

    @ParameterizedTest
    @EnumSource(Counts.class)
    void syncChatDecoratorDistinguishesMissingFromZero(Counts counts) {
        var target = mock(ChatModel.class);
        var request = new Prompt("fixture");
        var response = chat(counts.usage);
        when(target.call(request)).thenReturn(response);
        try (var langfuse = langfuse()) {
            assertThat(new TracingSpringAiChatModel(target, langfuse).call(request)).isSameAs(response);
            assertCounts(counts.input, counts.output, counts.total);
        }
    }

    @ParameterizedTest
    @EnumSource(Counts.class)
    void streamDecoratorDistinguishesMissingFromZeroAndKeepsReportedCounts(Counts counts) {
        var target = mock(ChatModel.class);
        var request = new Prompt("fixture");
        var response = chat(counts.usage);
        var empty = chat(new EmptyUsage());
        var zero = chat(new DefaultUsage(0, 0, 0));
        var chunks = counts == Counts.MISSING || counts == Counts.PARTIAL
                ? List.of(empty, response, empty) : List.of(empty, response, zero, empty);
        when(target.stream(request)).thenReturn(Flux.fromIterable(chunks));
        try (var langfuse = langfuse()) {
            var received = new java.util.ArrayList<ChatResponse>();
            new TracingSpringAiChatModel(target, langfuse).stream(request).subscribe(received::add);
            assertThat(received).containsExactlyElementsOf(chunks);
            assertCounts(counts.input, counts.output, counts.total);
        }
    }

    @ParameterizedTest
    @EnumSource(Counts.class)
    void embeddingDecoratorDistinguishesMissingFromZero(Counts counts) {
        var target = mock(EmbeddingModel.class);
        var request = embeddingRequest();
        var response = embedding(counts.usage);
        when(target.call(request)).thenReturn(response);
        try (var langfuse = langfuse()) {
            assertThat(new TracingSpringAiEmbeddingModel(target, langfuse).call(request)).isSameAs(response);
            assertCounts(counts.input, null, counts.total);
        }
    }

    @ParameterizedTest
    @EnumSource(Counts.class)
    void nativeEmbeddingConventionDistinguishesMissingFromZero(Counts counts) {
        var registry = ObservationRegistry.create();
        var tracer = new OtelTracer(otel.getOpenTelemetry().getTracer("usage-fixture"),
                new OtelCurrentTraceContext(), event -> {});
        try (var langfuse = langfuse()) {
            registry.observationConfig().observationHandler(new SpringAiNativeObservationHandler(tracer, langfuse, false));
            var context = EmbeddingModelObservationContext.builder().provider("fixture")
                    .embeddingRequest(embeddingRequest()).build();
            EmbeddingModelObservationDocumentation.EMBEDDING_MODEL_OPERATION
                    .observation(null, new DefaultEmbeddingModelObservationConvention(), () -> context, registry)
                    .observe(() -> context.setResponse(embedding(counts.usage)));
            assertCounts(counts.input, null, counts.total);
        }
    }

    @ParameterizedTest
    @EnumSource(Counts.class)
    void nativeChatRemovesInvalidUsageFromBothTagSets(Counts counts) {
        var registry = ObservationRegistry.create();
        var tracer = new OtelTracer(otel.getOpenTelemetry().getTracer("usage-fixture"),
                new OtelCurrentTraceContext(), event -> {});
        try (var langfuse = langfuse()) {
            registry.observationConfig().observationHandler(new SpringAiNativeObservationHandler(tracer, langfuse, false));
            var context = ChatModelObservationContext.builder().provider("fixture").prompt(new Prompt("fixture")).build();
            context.addHighCardinalityKeyValue(KeyValue.of(LangfuseAttributes.GEN_AI_USAGE_INPUT_TOKENS,
                    String.valueOf(counts.usage.getPromptTokens())));
            context.addHighCardinalityKeyValue(KeyValue.of(LangfuseAttributes.GEN_AI_USAGE_OUTPUT_TOKENS,
                    String.valueOf(counts.usage.getCompletionTokens())));
            context.addLowCardinalityKeyValue(KeyValue.of(LangfuseAttributes.GEN_AI_USAGE_TOTAL_TOKENS,
                    String.valueOf(counts.usage.getTotalTokens())));
            Observation.createNotStarted("native-chat", () -> context, registry)
                    .observe(() -> context.setResponse(chat(counts.usage)));
            assertCounts(counts.input, counts.output, counts.total);
        }
    }

    private static LangfuseOtel langfuse() {
        return LangfuseOtel.externalBuilder(otel.getOpenTelemetry()).build();
    }

    private static ChatResponse chat(Usage usage) {
        return new ChatResponse(List.of(), ChatResponseMetadata.builder().model("fixture-chat").usage(usage).build());
    }

    private static EmbeddingRequest embeddingRequest() {
        var options = mock(EmbeddingOptions.class);
        when(options.getModel()).thenReturn("fixture-embedding");
        return new EmbeddingRequest(List.of("fixture"), options);
    }

    private static EmbeddingResponse embedding(Usage usage) {
        return new EmbeddingResponse(List.of(), new EmbeddingResponseMetadata("fixture-embedding", usage));
    }

    private static void assertCounts(String input, String output, String total) {
        assertThat(otel.getSpans()).hasSize(1);
        var span = otel.getSpans().get(0);
        assertThat(count(span, LangfuseAttributes.GEN_AI_USAGE_INPUT_TOKENS)).as("input").isEqualTo(input);
        assertThat(count(span, LangfuseAttributes.GEN_AI_USAGE_OUTPUT_TOKENS)).as("output").isEqualTo(output);
        assertThat(count(span, LangfuseAttributes.GEN_AI_USAGE_TOTAL_TOKENS)).as("total").isEqualTo(total);
    }

    private static String count(SpanData span, String key) {
        return span.getAttributes().asMap().entrySet().stream()
                .filter(entry -> entry.getKey().getKey().equals(key))
                .map(entry -> entry.getValue().toString())
                .findFirst().orElse(null);
    }
}
