package io.github.chomingi.langfuse.otel;

import io.github.chomingi.langfuse.otel.spring.LangfuseOtelProperties;
import io.github.chomingi.langfuse.otel.spring.LangfuseReactiveContextFilter;
import io.github.chomingi.langfuse.otel.spring.TracingSpringAiChatModel;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.testing.junit5.OpenTelemetryExtension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.core.ResolvableType;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEventHttpMessageWriter;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;
import reactor.test.publisher.TestPublisher;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static io.opentelemetry.api.common.AttributeKey.stringKey;
import static org.assertj.core.api.Assertions.assertThat;

class SpringAiSseDisconnectTest {

    @RegisterExtension
    static final OpenTelemetryExtension otel = OpenTelemetryExtension.create();

    @Test
    void disconnectAfterFirstEventCancelsProviderWithoutRecordingPartialOutput() {
        TestPublisher<ChatResponse> provider = TestPublisher.create();
        ChatModel delegate = new ChatModel() {
            @Override
            public ChatResponse call(Prompt prompt) {
                throw new AssertionError("Expected a streaming request");
            }

            @Override
            public Flux<ChatResponse> stream(Prompt prompt) {
                return provider.flux();
            }
        };
        LangfuseOtel langfuse = LangfuseOtel.externalBuilder(otel.getOpenTelemetry())
                .contentCapturePolicy(ContentCapturePolicy.builder().captureOutput(true).build())
                .build();
        ChatModel model = new TracingSpringAiChatModel(delegate, langfuse);
        LangfuseOtelProperties properties = new LangfuseOtelProperties();
        properties.getContext().setCaptureUserId(true);
        properties.getContext().setCaptureSessionId(true);
        LangfuseReactiveContextFilter filter = new LangfuseReactiveContextFilter(properties);
        MockServerWebExchange exchange = MockServerWebExchange.builder(MockServerHttpRequest.get("/chat"))
                .principal(() -> "private-principal").build();
        exchange.getAttributes().put(LangfuseReactiveContextFilter.USER_ID_ATTRIBUTE, "sse-user");
        exchange.getAttributes().put(LangfuseReactiveContextFilter.SESSION_ID_ATTRIBUTE, "sse-conversation");
        StringBuilder wire = new StringBuilder();
        exchange.getResponse().setWriteHandler(body -> body.doOnNext(buffer -> {
            try {
                wire.append(buffer.toString(StandardCharsets.UTF_8));
            } finally {
                DataBufferUtils.release(buffer);
            }
        }).then());

        ServerSentEventHttpMessageWriter writer = new ServerSentEventHttpMessageWriter();
        Flux<String> tokens = model.stream(new Prompt("question"))
                .map(chunk -> chunk.getResult().getOutput().getText());
        ChatResponse first = new ChatResponse(List.of(new Generation(new AssistantMessage("partial"))));
        StepVerifier.create(filter.filter(exchange, request -> writer.write(tokens,
                        ResolvableType.forClass(String.class), MediaType.TEXT_EVENT_STREAM,
                        request.getResponse(), Map.of())))
                .then(() -> provider.next(first))
                .then(() -> {
                    assertThat(wire.toString()).isEqualTo("data:partial\n\n");
                    assertThat(otel.getSpans()).isEmpty();
                })
                .thenCancel()
                .verify(Duration.ofSeconds(5));

        provider.assertCancelled().assertNoSubscribers();
        assertThat(Span.current().getSpanContext().isValid()).isFalse();
        assertThat(otel.getSpans()).singleElement().satisfies(span -> {
            assertThat(span.getStatus().getStatusCode()).isEqualTo(StatusCode.UNSET);
            assertThat(span.getAttributes().get(stringKey(LangfuseAttributes.TRACE_USER_ID))).isEqualTo("sse-user");
            assertThat(span.getAttributes().get(stringKey(LangfuseAttributes.TRACE_SESSION_ID)))
                    .isEqualTo("sse-conversation");
            assertThat(span.getAttributes().get(stringKey(LangfuseAttributes.OBSERVATION_OUTPUT))).isNull();
            assertThat(span.getAttributes().get(stringKey(LangfuseAttributes.OBSERVATION_STATUS_MESSAGE)))
                    .isEqualTo("cancelled");
        });
    }
}
