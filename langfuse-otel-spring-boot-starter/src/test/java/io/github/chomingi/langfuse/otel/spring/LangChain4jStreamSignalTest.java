package io.github.chomingi.langfuse.otel.spring;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import io.github.chomingi.langfuse.otel.ContentCapturePolicy;
import io.github.chomingi.langfuse.otel.LangfuseAttributes;
import io.github.chomingi.langfuse.otel.LangfuseOtel;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.junit5.OpenTelemetryExtension;
import io.opentelemetry.sdk.trace.ReadableSpan;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class LangChain4jStreamSignalTest {

    private static final AttributeKey<String> FIRST_TEXT =
            AttributeKey.stringKey(LangfuseAttributes.OBSERVATION_COMPLETION_START_TIME);
    private static final AttributeKey<String> OUTPUT =
            AttributeKey.stringKey(LangfuseAttributes.OBSERVATION_OUTPUT);

    @RegisterExtension
    static final OpenTelemetryExtension otel = OpenTelemetryExtension.create();

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void onlyFirstNonemptyTextSetsTimeEvenWithCaptureDisabled(boolean capture) {
        RecordingHandler consumer = new RecordingHandler();
        StreamingChatResponseHandler callback = start(capture, consumer);
        callback.onPartialResponse(null);
        callback.onPartialResponse("");
        callback.onPartialResponse("X");
        callback.onPartialResponse("Y");
        callback.onCompleteResponse(answer("XY"));

        assertThat(consumer.partials).containsExactly(null, "", "X", "Y");
        String time = consumer.times.get(2);
        assertThat(time).isNotBlank();
        assertThat(consumer.times).containsExactly(null, null, time, time);
        SpanData span = finished();
        assertThat(span.getAttributes().get(FIRST_TEXT)).isEqualTo(time);
        assertThat(span.getAttributes().get(OUTPUT)).isEqualTo(capture ? "XY" : null);
    }

    @Test
    void whitespaceIsARealTextToken() {
        RecordingHandler consumer = new RecordingHandler();
        StreamingChatResponseHandler callback = start(false, consumer);
        callback.onPartialResponse(" ");
        callback.onCompleteResponse(answer(" "));
        assertThat(finished().getAttributes().get(FIRST_TEXT)).isNotBlank();
    }

    @Test
    void emptyPartialsAndACompleteResponseDoNotInventATime() {
        StreamingChatResponseHandler callback = start(false, new RecordingHandler());
        callback.onPartialResponse("");
        callback.onPartialResponse(null);
        callback.onCompleteResponse(answer("final only"));
        assertThat(finished().getAttributes().get(FIRST_TEXT)).isNull();
    }

    @Test
    void earlyFailureKeepsErrorWithoutTimeOrPartialOutput() {
        RecordingHandler consumer = new RecordingHandler();
        StreamingChatResponseHandler callback = start(true, consumer);
        callback.onPartialResponse("");
        var failure = new IllegalStateException("private-detail");
        callback.onError(failure);
        assertThat(consumer.failure).isSameAs(failure);
        SpanData span = finished();
        assertThat(span.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
        assertThat(span.getAttributes().get(FIRST_TEXT)).isNull();
        assertThat(span.getAttributes().get(OUTPUT)).isNull();
        assertThat(span.toString()).doesNotContain("private-detail");
    }

    @Test
    void typedPartialRecordsTimeAndCancellationWithoutRetainingOutput() throws Exception {
        // These callback types are absent from the minimum supported LangChain4j 1.0.0.
        String prefix = "dev.langchain4j.model.chat.response.";
        ClassLoader loader = StreamingChatResponseHandler.class.getClassLoader();
        assumeTrue(loader.getResource((prefix + "PartialResponseContext").replace('.', '/') + ".class") != null);
        Class<?> partial = Class.forName(prefix + "PartialResponse");
        Class<?> context = Class.forName(prefix + "PartialResponseContext");
        Class<?> handle = Class.forName(prefix + "StreamingHandle");
        AtomicInteger cancellations = new AtomicInteger();
        Object original = Proxy.newProxyInstance(loader, new Class<?>[]{handle}, (proxy, method, args) -> {
            if ("cancel".equals(method.getName())) cancellations.incrementAndGet();
            return cancellations.get() > 0;
        });
        List<String> times = new ArrayList<>();
        StreamingChatResponseHandler consumer = (StreamingChatResponseHandler) Proxy.newProxyInstance(
                loader, new Class<?>[]{StreamingChatResponseHandler.class}, (proxy, method, args) -> {
                    assertThat(method.getName()).isEqualTo("onPartialResponse");
                    times.add(currentTime());
                    if (args[0] != null) {
                        Object wrapped = context.getMethod("streamingHandle").invoke(args[1]);
                        handle.getMethod("cancel").invoke(wrapped);
                        handle.getMethod("cancel").invoke(wrapped);
                    }
                    return null;
                });

        StreamingChatResponseHandler callback = start(true, consumer);
        Object ctx = context.getConstructor(handle).newInstance(original);
        var send = StreamingChatResponseHandler.class.getMethod("onPartialResponse", partial, context);
        send.invoke(callback, null, ctx);
        send.invoke(callback, partial.getConstructor(String.class).newInstance("hidden fragment"), ctx);
        callback.onCompleteResponse(answer("late"));
        assertThat(cancellations).hasValue(1);
        SpanData span = finished();
        String time = span.getAttributes().get(FIRST_TEXT);
        assertThat(time).isNotBlank();
        assertThat(times).containsExactly(null, time);
        assertThat(span.getStatus().getStatusCode()).isEqualTo(StatusCode.UNSET);
        assertThat(span.getAttributes().get(AttributeKey.stringKey(LangfuseAttributes.OBSERVATION_STATUS_MESSAGE)))
                .isEqualTo("cancelled");
        assertThat(span.getAttributes().get(OUTPUT)).isNull();
        assertThat(span.toString()).doesNotContain("hidden fragment");
    }

    @Test
    void droppedSpanSkipsContentReadsAndStillDeliversCallbacks() {
        AtomicInteger reads = new AtomicInteger();
        ChatRequest request = ChatRequest.builder().messages(new UserMessage("input") {
            @Override public List<Content> contents() {
                reads.incrementAndGet();
                return super.contents();
            }
        }).build();
        ChatResponse response = ChatResponse.builder().aiMessage(new AiMessage("output") {
            @Override public String text() {
                reads.incrementAndGet();
                return super.text();
            }
        }).build();
        try (var sdk = OpenTelemetrySdk.builder().setTracerProvider(SdkTracerProvider.builder()
                .setSampler(Sampler.alwaysOff()).build()).build()) {
            LangfuseOtel client = LangfuseOtel.externalBuilder(sdk)
                    .contentCapturePolicy(ContentCapturePolicy.captureAll()).build();
            DeferredModel delegate = new DeferredModel();
            var consumer = new RecordingHandler();
            reads.set(0);
            new TracingStreamingLangChain4jChatModel(delegate, client).doChat(request, consumer);
            delegate.callback.onPartialResponse("output");
            delegate.callback.onCompleteResponse(response);
            assertThat(consumer.partials).containsExactly("output");
            assertThat(consumer.response).isSameAs(response);
            assertThat(reads).hasValue(0);

            var sync = new dev.langchain4j.model.chat.ChatModel() {
                @Override public ChatResponse doChat(ChatRequest ignored) { return response; }
            };
            assertThat(new TracingLangChain4jChatModel(sync, client).chat(request)).isSameAs(response);
            assertThat(new TracingStreamingLangChain4jChatModel(sync, client).doChat(request)).isSameAs(response);
            assertThat(reads).hasValue(0);
        }
    }

    private StreamingChatResponseHandler start(boolean capture, StreamingChatResponseHandler consumer) {
        LangfuseOtel client = LangfuseOtel.externalBuilder(otel.getOpenTelemetry())
                .contentCapturePolicy(ContentCapturePolicy.builder().captureOutput(capture).build()).build();
        DeferredModel delegate = new DeferredModel();
        var request = ChatRequest.builder().messages(UserMessage.from("request")).build();
        new TracingStreamingLangChain4jChatModel(delegate, client).doChat(request, consumer);
        return delegate.callback;
    }

    private static ChatResponse answer(String text) {
        return ChatResponse.builder().aiMessage(AiMessage.from(text)).build();
    }

    private static SpanData finished() {
        assertThat(otel.getSpans()).hasSize(1);
        return otel.getSpans().get(0);
    }

    private static String currentTime() {
        return ((ReadableSpan) Span.current()).getAttribute(FIRST_TEXT);
    }

    private static class DeferredModel implements StreamingChatModel {
        StreamingChatResponseHandler callback;

        @Override public void doChat(ChatRequest request, StreamingChatResponseHandler handler) {
            callback = handler;
        }
    }

    private static class RecordingHandler implements StreamingChatResponseHandler {
        final List<String> partials = new ArrayList<>();
        final List<String> times = new ArrayList<>();
        Throwable failure;
        ChatResponse response;

        @Override public void onPartialResponse(String partial) {
            partials.add(partial);
            if (Span.current().isRecording()) times.add(currentTime());
        }
        @Override public void onCompleteResponse(ChatResponse result) { response = result; }
        @Override public void onError(Throwable error) { failure = error; }
    }
}
