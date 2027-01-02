package io.github.chomingi.langfuse.otel.spring;

import io.github.chomingi.langfuse.otel.LangfuseAttributes;
import io.github.chomingi.langfuse.otel.LangfuseOtel;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.sdk.testing.junit5.OpenTelemetryExtension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;
import reactor.test.publisher.TestPublisher;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SpringAiResubscriptionTest {
    @RegisterExtension
    static final OpenTelemetryExtension otel = OpenTelemetryExtension.create();

    @ParameterizedTest
    @ValueSource(strings = {"repeat", "repeatWhen", "retry"})
    void resubscribingDuringTerminalSignalKeepsTheRequestParent(String operator) throws Exception {
        var delegate = mock(ChatModel.class);
        var prompt = new Prompt("hello");
        var first = TestPublisher.<ChatResponse>create();
        var second = TestPublisher.<ChatResponse>create();
        var a = new ChatResponse(List.of(new Generation(new AssistantMessage("a"))));
        var b = new ChatResponse(List.of(new Generation(new AssistantMessage("b"))));
        when(delegate.stream(prompt)).thenReturn(first.flux()).thenReturn(second.flux());
        var parent = otel.getOpenTelemetry().getTracer("test").spanBuilder("request").startSpan();
        try (var lf = LangfuseOtel.externalBuilder(otel.getOpenTelemetry()).build()) {
            var stream = new TracingSpringAiChatModel(delegate, lf).stream(prompt);
            Flux<ChatResponse> repeated = switch (operator) {
                case "repeat" -> stream.repeat(1);
                case "repeatWhen" -> stream.repeatWhen(signals -> signals.index().takeWhile(t -> t.getT1() == 0));
                default -> stream.retry(1);
            };
            CompletableFuture<List<ChatResponse>> result;
            try (var ignored = parent.makeCurrent()) {
                result = repeated.collectList().toFuture();
            }
            first.assertSubscribers(1);
            if ("retry".equals(operator)) first.error(new IllegalStateException("retry"));
            else first.emit(a);
            second.assertSubscribers(1);
            second.emit(b);
            assertThat(result.get(3, TimeUnit.SECONDS)).containsExactlyElementsOf(
                    "retry".equals(operator) ? List.of(b) : List.of(a, b));
            assertThat(Span.current().getSpanContext().isValid()).isFalse();
            assertThat(otel.getSpans()).hasSize(2).allSatisfy(span ->
                    assertThat(span.getParentSpanId()).isEqualTo(parent.getSpanContext().getSpanId()));
        } finally {
            parent.end();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"take", "next"})
    void repeatingAfterEarlyCancellationKeepsTheRequestParent(String operator) throws Exception {
        var delegate = mock(ChatModel.class);
        var prompt = new Prompt("early cancellation");
        var first = TestPublisher.<ChatResponse>create();
        var second = TestPublisher.<ChatResponse>create();
        var a = new ChatResponse(List.of(new Generation(new AssistantMessage("a"))));
        var b = new ChatResponse(List.of(new Generation(new AssistantMessage("b"))));
        when(delegate.stream(prompt)).thenReturn(first.flux()).thenReturn(second.flux());
        var parent = otel.getOpenTelemetry().getTracer("test").spanBuilder("request").startSpan();
        try (var lf = LangfuseOtel.externalBuilder(otel.getOpenTelemetry()).build()) {
            var stream = new TracingSpringAiChatModel(delegate, lf).stream(prompt);
            var repeated = "take".equals(operator) ? stream.take(1).repeat(1) : stream.next().repeat(1);
            CompletableFuture<List<ChatResponse>> result;
            try (var ignored = parent.makeCurrent()) {
                result = repeated.collectList().toFuture();
            }
            first.assertSubscribers(1);
            first.next(a);
            first.assertCancelled();
            second.assertSubscribers(1);
            second.next(b);
            second.assertCancelled();
            assertThat(result.get(3, TimeUnit.SECONDS)).containsExactly(a, b);
            assertThat(otel.getSpans()).hasSize(2).allSatisfy(span -> {
                assertThat(span.getParentSpanId()).isEqualTo(parent.getSpanContext().getSpanId());
                assertThat(span.getAttributes().get(AttributeKey.stringKey(
                        LangfuseAttributes.OBSERVATION_STATUS_MESSAGE))).isEqualTo("cancelled");
            });
        } finally {
            parent.end();
        }
    }

    @Test
    void activeOnNextCanStillCreateANestedSubscription() {
        var delegate = mock(ChatModel.class);
        var prompt = new Prompt("nested");
        var first = TestPublisher.<ChatResponse>create();
        var item = new ChatResponse(List.of(new Generation(new AssistantMessage("x"))));
        when(delegate.stream(prompt)).thenReturn(first.flux()).thenReturn(Flux.just(item));
        try (var lf = LangfuseOtel.externalBuilder(otel.getOpenTelemetry()).build()) {
            var stream = new TracingSpringAiChatModel(delegate, lf).stream(prompt);
            var result = stream.flatMap(ignored -> stream).collectList().toFuture();
            first.emit(item);
            assertThat(result.join()).containsExactly(item);
            var spans = otel.getSpans();
            assertThat(spans).hasSize(2);
            assertThat(spans.get(0).getParentSpanId()).isEqualTo(spans.get(1).getSpanId());
            assertThat(spans.get(1).getParentSpanContext().isValid()).isFalse();
        }
    }
}
