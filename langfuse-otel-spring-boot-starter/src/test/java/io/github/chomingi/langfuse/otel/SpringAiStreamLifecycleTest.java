package io.github.chomingi.langfuse.otel;

import io.github.chomingi.langfuse.otel.spring.TracingSpringAiChatModel;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.testing.junit5.OpenTelemetryExtension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.ai.chat.messages.AssistantMessage;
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
import java.util.List;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static io.opentelemetry.api.common.AttributeKey.longKey;
import static io.opentelemetry.api.common.AttributeKey.stringKey;
import static org.assertj.core.api.Assertions.assertThat;

class SpringAiStreamLifecycleTest {

    @RegisterExtension
    static final OpenTelemetryExtension otel = OpenTelemetryExtension.create();

    @Test
    void downstreamTimeoutCancelsTheProviderBeforeItsFirstChunk() {
        TestPublisher<ChatResponse> provider = TestPublisher.create();
        Duration deadline = Duration.ofSeconds(30);
        StepVerifier.withVirtualTime(() -> stream(provider.flux(), ContentCapturePolicy.metadataOnly())
                        .timeout(deadline))
                .thenAwait(deadline)
                .expectError(TimeoutException.class)
                .verify(Duration.ofSeconds(5));

        provider.assertCancelled().assertNoSubscribers();
        assertThat(otel.getSpans()).singleElement().satisfies(span -> {
            assertThat(span.getStatus().getStatusCode()).isEqualTo(StatusCode.UNSET);
            assertThat(span.getEvents()).isEmpty();
            assertThat(span.getAttributes().get(stringKey(LangfuseAttributes.OBSERVATION_STATUS_MESSAGE)))
                    .isEqualTo("cancelled");
            assertThat(span.getAttributes().get(stringKey(LangfuseAttributes.OBSERVATION_LEVEL))).isNull();
        });
    }

    @Test
    void providerTimeoutPreservesTheErrorAndDropsPartialOutput() {
        TimeoutException timeout = new TimeoutException("synthetic provider timeout");
        ChatResponse partial = chunk("partial");
        Flux<ChatResponse> source = Flux.just(partial).concatWith(Flux.error(timeout));
        StepVerifier.create(stream(source, ContentCapturePolicy.captureAll()))
                .expectNext(partial)
                .expectErrorSatisfies(error -> assertThat(error).isSameAs(timeout))
                .verify(Duration.ofSeconds(5));

        assertThat(otel.getSpans()).singleElement().satisfies(span -> {
            assertThat(span.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
            assertThat(span.getAttributes().get(stringKey(LangfuseAttributes.OBSERVATION_STATUS_MESSAGE)))
                    .isEqualTo(TimeoutException.class.getName());
            assertThat(span.getAttributes().get(stringKey(LangfuseAttributes.OBSERVATION_OUTPUT))).isNull();
        });
    }

    @Test
    void explicitParentWithoutMetadataIsIsolatedFromTheSubscribingThread() {
        LangfuseTraceContext ambient = LangfuseTraceContext.builder()
                .userId("ambient-user").sessionId("ambient-session").build();
        Span request = otel.getOpenTelemetry().getTracer("test").spanBuilder("other-request").startSpan();
        AtomicReference<LangfuseTraceContext> observed = new AtomicReference<>();
        Flux<ChatResponse> source = Flux.defer(() -> {
            observed.set(LangfuseContext.current());
            return Flux.just(chunk("ok"));
        });
        try (Scope ignored = LangfuseContext.makeCurrent(ambient)) {
            stream(source, ContentCapturePolicy.metadataOnly())
                    .contextWrite(context -> context.put(Context.class, Context.root().with(request)))
                    .blockLast(Duration.ofSeconds(5));

            assertThat(otel.getSpans()).singleElement().satisfies(span -> {
                assertThat(span.getParentSpanId()).isEqualTo(request.getSpanContext().getSpanId());
                assertThat(span.getAttributes().get(stringKey(LangfuseAttributes.TRACE_USER_ID))).isNull();
                assertThat(span.getAttributes().get(stringKey(LangfuseAttributes.TRACE_SESSION_ID))).isNull();
            });
            assertThat(observed.get().getUserId()).isNull();
            assertThat(observed.get().getSessionId()).isNull();
            assertThat(LangfuseContext.getUserId()).isEqualTo("ambient-user");
        } finally {
            request.end();
        }
    }

    @Test
    void implicitSubscriptionUsesCurrentRequestOverrides() {
        try (Scope ignored = LangfuseContext.makeCurrent(
                LangfuseTraceContext.builder().userId("initial").build())) {
            LangfuseContext.setUserId("updated");
            stream(Flux.just(chunk("ok")), ContentCapturePolicy.metadataOnly()).blockLast(Duration.ofSeconds(5));
            assertThat(otel.getSpans()).singleElement().satisfies(span ->
                    assertThat(span.getAttributes().get(stringKey(LangfuseAttributes.TRACE_USER_ID)))
                            .isEqualTo("updated"));
        }
    }

    @Test
    void unreadableChunkDropsTheWholeCaptureButPreservesUsageAndAllResponses() {
        AtomicInteger redactions = new AtomicInteger();
        ContentCapturePolicy policy = ContentCapturePolicy.builder().captureOutput(true)
                .redactor((type, text) -> {
                    redactions.incrementAndGet();
                    return text;
                }).build();
        ChatResponse first = chunk("first");
        ChatResponse last = chunk("last");
        ChatResponse unreadable = new ChatResponse(List.of(), ChatResponseMetadata.builder()
                .usage(new DefaultUsage(5, 3)).build()) {
            @Override
            public Generation getResult() {
                throw new IllegalStateException("synthetic conversion failure");
            }
        };

        StepVerifier.create(stream(Flux.just(first, unreadable, last), policy))
                .expectNext(first, unreadable, last)
                .expectComplete().verify(Duration.ofSeconds(5));

        assertThat(otel.getSpans()).singleElement().satisfies(span -> {
            assertThat(span.getStatus().getStatusCode()).isEqualTo(StatusCode.UNSET);
            assertThat(span.getAttributes().get(stringKey(LangfuseAttributes.OBSERVATION_OUTPUT))).isNull();
            assertThat(span.getAttributes().get(longKey(LangfuseAttributes.GEN_AI_USAGE_TOTAL_TOKENS)))
                    .isEqualTo(8L);
        });
        assertThat(redactions).hasValue(0);
    }

    private ChatResponse chunk(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }

    private Flux<ChatResponse> stream(Flux<ChatResponse> source, ContentCapturePolicy policy) {
        ChatModel delegate = new ChatModel() {
            @Override
            public ChatResponse call(Prompt prompt) {
                throw new AssertionError("Expected a streaming request");
            }

            @Override
            public Flux<ChatResponse> stream(Prompt prompt) {
                return source;
            }
        };
        LangfuseOtel langfuse = LangfuseOtel.externalBuilder(otel.getOpenTelemetry())
                .contentCapturePolicy(policy).build();
        return new TracingSpringAiChatModel(delegate, langfuse).stream(new Prompt("question"));
    }
}
