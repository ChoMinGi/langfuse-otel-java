package io.github.chomingi.langfuse.otel.spring;

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.model.output.TokenUsage;
import io.github.chomingi.langfuse.otel.LangfuseOtel;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.testing.junit5.OpenTelemetryExtension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class ModelTelemetryIntegrityTest {
    @RegisterExtension
    static final OpenTelemetryExtension otel = OpenTelemetryExtension.create();

    @Test
    void useStableNamesForAnonymousSyntheticAndSuffixOnlyModels() {
        class ChatModel {}
        class TestChatModel {}
        Runnable lambda = () -> {};
        for (Object model : List.of(new Object() {}, lambda, new ChatModel())) {
            assertThat(ModelSpanNameSupport.resolve(model, "chat", "ChatModel")).isEqualTo("chat");
        }
        assertThat(ModelSpanNameSupport.resolve(new TestChatModel(), "chat", "ChatModel"))
                .isEqualTo("test.chat");
    }

    @Test
    void chatAndStreamingPreserveValidCountsAndOmitProviderIds() {
        var request = ChatRequest.builder().messages(UserMessage.from("synthetic")).build();
        var answer = ChatResponse.builder().aiMessage(AiMessage.from("ok"))
                .id("private-id@example.invalid").tokenUsage(new TokenUsage(-1, 0, -1)).build();
        var sync = new ChatModel() {
            @Override public ChatResponse doChat(ChatRequest req) { return answer; }
        };
        var async = new StreamingChatModel() {
            @Override public void doChat(ChatRequest req, StreamingChatResponseHandler handler) {
                handler.onCompleteResponse(answer);
            }
        };
        try (var client = LangfuseOtel.externalBuilder(otel.getOpenTelemetry()).build()) {
            assertThat(new TracingLangChain4jChatModel(sync, client).chat(request)).isSameAs(answer);
            var result = new AtomicReference<ChatResponse>();
            new TracingStreamingLangChain4jChatModel(async, client).chat(request, new StreamingChatResponseHandler() {
                @Override public void onPartialResponse(String delta) {}
                @Override public void onCompleteResponse(ChatResponse response) { result.set(response); }
                @Override public void onError(Throwable err) { throw new AssertionError(err); }
            });
            assertThat(result.get()).isSameAs(answer);
            assertThat(otel.getSpans()).hasSize(2).allSatisfy(s -> {
                assertThat(s.getAttributes().get(AttributeKey.longKey("gen_ai.usage.input_tokens"))).isNull();
                assertThat(s.getAttributes().get(AttributeKey.longKey("gen_ai.usage.output_tokens"))).isZero();
                assertThat(s.getAttributes().get(AttributeKey.longKey("gen_ai.usage.total_tokens"))).isNull();
                assertThat(s.getAttributes().toString()).doesNotContain("private-id");
                assertThat(s.getName()).isEqualTo("chat");
            });
        }
    }

    @Test
    void embeddingIgnoresNegativeInputWithoutLosingTheReportedTotal() {
        var answer = Response.from(List.of(Embedding.from(new float[]{1f})), new TokenUsage(-1, 0, 9));
        try (var client = LangfuseOtel.externalBuilder(otel.getOpenTelemetry()).build()) {
            var wrapped = new TracingLangChain4jEmbeddingModel(new EmbeddingModel() {
                @Override public Response<List<Embedding>> embedAll(List<TextSegment> segments) { return answer; }
            }, client);
            assertThat(wrapped.embedAll(List.of(TextSegment.from("synthetic")))).isSameAs(answer);
            assertThat(otel.getSpans()).singleElement().satisfies(s -> {
                assertThat(s.getAttributes().get(AttributeKey.longKey("gen_ai.usage.input_tokens"))).isNull();
                assertThat(s.getAttributes().get(AttributeKey.longKey("gen_ai.usage.total_tokens"))).isEqualTo(9L);
            });
        }
    }
}
