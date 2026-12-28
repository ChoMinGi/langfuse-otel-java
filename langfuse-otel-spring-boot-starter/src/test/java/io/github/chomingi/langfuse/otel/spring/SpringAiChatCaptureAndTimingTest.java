package io.github.chomingi.langfuse.otel.spring;

import io.github.chomingi.langfuse.otel.ContentCapturePolicy;
import io.github.chomingi.langfuse.otel.LangfuseAttributes;
import io.github.chomingi.langfuse.otel.LangfuseOtel;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.testing.junit5.OpenTelemetryExtension;
import io.opentelemetry.sdk.trace.ReadableSpan;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import io.opentelemetry.sdk.trace.samplers.SamplingDecision;
import io.opentelemetry.sdk.trace.samplers.SamplingResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;
import reactor.test.publisher.TestPublisher;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static io.opentelemetry.api.common.AttributeKey.longKey;
import static io.opentelemetry.api.common.AttributeKey.stringKey;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SpringAiChatCaptureAndTimingTest {

    @RegisterExtension
    static final OpenTelemetryExtension otel = OpenTelemetryExtension.create();

    private final TestPublisher<ChatResponse> source = TestPublisher.create();
    private ReadableSpan generation;

    @ParameterizedTest
    @EnumSource(SamplingDecision.class)
    void readsContentOnlyForRecordingSpans(SamplingDecision decision) {
        var sampler = mock(Sampler.class, org.mockito.Mockito.CALLS_REAL_METHODS);
        when(sampler.shouldSample(any(), any(), any(), any(), any(), any())).thenReturn(SamplingResult.create(decision));
        var exporter = InMemorySpanExporter.create();
        var provider = SdkTracerProvider.builder().setSampler(sampler)
                .addSpanProcessor(SimpleSpanProcessor.builder(exporter).setExportUnsampledSpans(true).build()).build();
        var redactions = new AtomicInteger();
        var policy = ContentCapturePolicy.builder().captureInput(true).captureOutput(true)
                .redactor((type, text) -> { redactions.incrementAndGet(); return "masked"; }).build();
        var input = mock(Prompt.class);
        when(input.getInstructions()).thenReturn(List.of(new UserMessage("input")));
        var output = mock(AssistantMessage.class);
        when(output.getText()).thenReturn("output");
        var response = new ChatResponse(List.of(new Generation(output)));
        var delegate = mock(ChatModel.class);
        when(delegate.call(input)).thenReturn(response);
        when(delegate.stream(input)).thenReturn(Flux.just(response));
        boolean dropped = decision == SamplingDecision.DROP;

        try (var sdk = OpenTelemetrySdk.builder().setTracerProvider(provider).build();
             var langfuse = LangfuseOtel.externalBuilder(sdk).contentCapturePolicy(policy).build();
             var buffers = dropped ? mockConstruction(BoundedTextAccumulator.class) : null) {
            var model = new TracingSpringAiChatModel(delegate, langfuse);
            assertThat(model.call(input)).isSameAs(response);
            assertThat(model.stream(input).blockLast(Duration.ofSeconds(5))).isSameAs(response);
            if (dropped) assertThat(buffers.constructed()).isEmpty();
            verify(input, times(dropped ? 0 : 2)).getInstructions();
            verify(output, times(dropped ? 0 : 2)).getText();
            assertThat(redactions).hasValue(dropped ? 0 : 4);
            assertThat(exporter.getFinishedSpanItems()).hasSize(dropped ? 0 : 2).allSatisfy(span -> {
                assertThat(span.getAttributes().get(stringKey(LangfuseAttributes.OBSERVATION_INPUT))).isEqualTo("masked");
                assertThat(span.getAttributes().get(stringKey(LangfuseAttributes.OBSERVATION_OUTPUT))).isEqualTo("masked");
            });
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void startsAtFirstNonemptyTextRegardlessOfCapture(boolean capture) {
        var metadata = metadata();
        var empty = text("");
        var missing = text(null);
        var assistant = mock(AssistantMessage.class);
        when(assistant.getToolCalls()).thenReturn(List.of(new AssistantMessage.ToolCall("id", "function", "tool", "{}")));
        var tool = new ChatResponse(List.of(new Generation(assistant)));
        var first = text(" ");
        var last = text("X");
        var start = new AtomicReference<String>();

        StepVerifier.create(stream(capture))
                .then(() -> source.next(metadata, empty, missing, tool))
                .expectNext(metadata, empty, missing, tool)
                .then(() -> assertThat(completionStart()).isNull())
                .then(() -> source.next(first))
                .expectNext(first)
                .then(() -> {
                    start.set(completionStart());
                    assertThat(Instant.parse(start.get())).isNotNull();
                })
                .then(() -> source.next(last))
                .expectNext(last)
                .then(source::complete)
                .expectComplete().verify(Duration.ofSeconds(5));

        assertThat(otel.getSpans()).singleElement().satisfies(span -> {
            var attrs = span.getAttributes();
            assertThat(attrs.get(stringKey(LangfuseAttributes.OBSERVATION_COMPLETION_START_TIME))).isEqualTo(start.get());
            assertThat(attrs.get(stringKey(LangfuseAttributes.OBSERVATION_OUTPUT))).isEqualTo(capture ? " X" : null);
            assertThat(attrs.get(longKey(LangfuseAttributes.GEN_AI_USAGE_TOTAL_TOKENS))).isEqualTo(8L);
        });
    }

    @Test
    void completionWithoutTextKeepsUsageOnly() {
        StepVerifier.create(stream(true))
                .then(() -> source.emit(metadata(), text(null), text("")))
                .expectNextCount(3)
                .expectComplete().verify(Duration.ofSeconds(5));

        assertNoText();
        assertThat(generation.toSpanData().getAttributes().get(longKey(LangfuseAttributes.GEN_AI_USAGE_TOTAL_TOKENS)))
                .isEqualTo(8L);
    }

    @Test
    void cancellationAfterMetadataDoesNotInventText() {
        StepVerifier.create(stream(false))
                .then(() -> source.next(metadata()))
                .expectNextCount(1)
                .thenCancel().verify(Duration.ofSeconds(5));

        source.assertCancelled();
        assertNoText();
        assertThat(generation.toSpanData().getAttributes().get(stringKey(LangfuseAttributes.OBSERVATION_STATUS_MESSAGE)))
                .isEqualTo("cancelled");
    }

    @Test
    void failureAfterEmptyTextPreservesFailureWithoutStartingText() {
        var failure = new IllegalStateException("synthetic");
        StepVerifier.create(stream(true))
                .then(() -> source.next(text("")))
                .expectNextCount(1)
                .then(() -> source.error(failure))
                .expectErrorSatisfies(error -> assertThat(error).isSameAs(failure))
                .verify(Duration.ofSeconds(5));

        assertNoText();
        assertThat(generation.toSpanData().getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
    }

    private String completionStart() {
        return generation.toSpanData().getAttributes().get(stringKey(LangfuseAttributes.OBSERVATION_COMPLETION_START_TIME));
    }

    private void assertNoText() {
        assertThat(otel.getSpans()).hasSize(1);
        assertThat(completionStart()).isNull();
        assertThat(generation.toSpanData().getAttributes().get(stringKey(LangfuseAttributes.OBSERVATION_OUTPUT))).isNull();
    }

    private static ChatResponse metadata() {
        return new ChatResponse(List.of(), ChatResponseMetadata.builder().usage(new DefaultUsage(5, 3)).build());
    }

    private static ChatResponse text(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }

    private Flux<ChatResponse> stream(boolean capture) {
        ChatModel delegate = new ChatModel() {
            @Override
            public ChatResponse call(Prompt prompt) {
                throw new AssertionError();
            }

            @Override
            public Flux<ChatResponse> stream(Prompt prompt) {
                generation = (ReadableSpan) Span.current();
                return source.flux();
            }
        };
        var langfuse = LangfuseOtel.externalBuilder(otel.getOpenTelemetry())
                .contentCapturePolicy(ContentCapturePolicy.builder().captureOutput(capture).build()).build();
        return new TracingSpringAiChatModel(delegate, langfuse).stream(new Prompt("fixture"));
    }
}
