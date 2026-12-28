package io.github.chomingi.langfuse.otel.spring;

import com.sun.net.httpserver.HttpServer;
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
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.retry.support.RetryTemplate;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class SpringAiUsageValidationTest {
    private static final String VALIDATION = "spring_ai.langfuse.usage.validation";
    private static final String DETAILS = "langfuse.observation.usage_details";
    private static final String TOTAL = "gen_ai.usage.total_tokens";
    private static final String REASON = "spring_ai.langfuse.usage.reason";
    private static final SpringAiUsageValidation.Counts VALID = new SpringAiUsageValidation.Counts(5, 3, 8, 2, 1);

    @Test
    void retriedSyncCallKeepsOneSpanAndUsesTheSuccessfulResponseOnce() throws Exception {
        var requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            boolean retry = requests.incrementAndGet() == 1;
            String body = retry ? "{\"error\":{\"message\":\"private-fixture-error\"}}" : """
                    {"id":"private-id","object":"chat.completion","created":1,"model":"gpt-4o-mini",
                     "choices":[{"index":0,"message":{"role":"assistant","content":"private-answer"},"finish_reason":"stop"}],
                     "usage":{"prompt_tokens":5,"completion_tokens":3,"total_tokens":8,
                              "prompt_tokens_details":{"cached_tokens":2},"completion_tokens_details":{"reasoning_tokens":1}}}
                    """;
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(retry ? 503 : 200, bytes.length);
            try (var output = exchange.getResponseBody()) {
                output.write(bytes);
            }
        });
        server.start();
        var exporter = InMemorySpanExporter.create();
        try (var provider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()) {
            var sdk = OpenTelemetrySdk.builder().setTracerProvider(provider).build();
            try (var lf = LangfuseOtel.externalBuilder(sdk).build()) {
                var registry = registry(sdk, lf);
                var original = OpenAiApi.builder().baseUrl("http://127.0.0.1:" + server.getAddress().getPort())
                        .apiKey("private-key").build();
                var api = SpringAiOpenAiObservability.instrument(original, registry);
                assertThat(SpringAiOpenAiObservability.instrument(api, registry)).isSameAs(api);
                var model = OpenAiChatModel.builder().openAiApi(api).observationRegistry(registry)
                        .retryTemplate(RetryTemplate.builder().maxAttempts(2).fixedBackoff(1).build()).build();
                var result = model.call(new Prompt("private-question"));
                assertThat(result.getResult().getOutput().getText()).isEqualTo("private-answer");
                assertThat(result.getMetadata().getUsage().getTotalTokens()).isEqualTo(8);
                assertThat(requests).hasValue(2);
                assertThat(exporter.getFinishedSpanItems()).singleElement().satisfies(span -> {
                    var tags = span.getAttributes();
                    assertThat(tags.get(AttributeKey.longKey("spring_ai.langfuse.provider.attempts"))).isEqualTo(2);
                    assertThat(tags.get(AttributeKey.longKey("spring_ai.langfuse.provider.failed_attempts"))).isOne();
                    assertThat(tags.get(AttributeKey.stringKey(VALIDATION))).isEqualTo("matched");
                    assertThat(tags.get(AttributeKey.stringKey(TOTAL))).isEqualTo("8");
                    assertThat(tags.get(AttributeKey.stringKey(DETAILS))).isEqualTo(
                            "{\"input\":3,\"output\":2,\"total\":8,\"input_cached_tokens\":2,\"output_reasoning_tokens\":1}");
                    assertThat(tags.toString() + span.getEvents()).doesNotContain("private-");
                });
            }
        } finally {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing_usage", "invalid_usage", "ambiguous", "cancelled", "error"})
    void neverReusesPreviousRoundsUsageWhenProviderReportIsUnsafe(String reason) {
        var exporter = InMemorySpanExporter.create();
        try (var provider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()) {
            var context = new Observation.Context();
            context.addLowCardinalityKeyValue(KeyValue.of(TOTAL, "26"));
            context.addHighCardinalityKeyValue(KeyValue.of(TOTAL, "26"));
            var state = new SpringAiUsageValidation();
            state.begin();
            switch (reason) {
                case "ambiguous" -> { state.usage(VALID); state.usage(VALID); }
                case "invalid_usage" -> state.usage(new SpringAiUsageValidation.Counts(5, 3, 10, null, null));
                case "cancelled" -> { state.usage(VALID); state.cancel(); }
                case "error" -> { state.usage(VALID); state.failed(); context.setError(new IllegalStateException()); }
                default -> { }
            }
            if (context.getError() == null) state.complete();
            var span = provider.get("validation").spanBuilder("usage").startSpan();
            assertThat(state.finish(context, span, new DefaultUsage(16, 10, 26))).isTrue();
            span.end();
            assertThat(context.getHighCardinalityKeyValue(TOTAL)).isNull();
            assertThat(context.getLowCardinalityKeyValue(TOTAL)).isNull();
            var tags = exporter.getFinishedSpanItems().get(0).getAttributes();
            assertThat(tags.get(AttributeKey.stringKey(VALIDATION))).isEqualTo("unverified");
            assertThat(tags.get(AttributeKey.stringKey(REASON))).isEqualTo(reason);
            assertThat(tags.get(AttributeKey.stringKey(TOTAL))).isNull();
            assertThat(tags.get(AttributeKey.stringKey(DETAILS))).isNull();
        }
    }

    @Test
    void aMissingClientHookLeavesFrameworkTagsIntactAndFlagsTheGap() {
        var exporter = InMemorySpanExporter.create();
        try (var provider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()) {
            var sdk = OpenTelemetrySdk.builder().setTracerProvider(provider).build();
            try (var lf = LangfuseOtel.externalBuilder(sdk).build()) {
                var registry = registry(sdk, lf);
                var context = ChatModelObservationContext.builder().provider("openai").prompt(new Prompt("private")).build();
                context.addHighCardinalityKeyValue(KeyValue.of(TOTAL, "26"));
                Observation.createNotStarted("chat", () -> context, registry).start().stop();
                var tags = exporter.getFinishedSpanItems().get(0).getAttributes();
                assertThat(tags.get(AttributeKey.stringKey(VALIDATION))).isEqualTo("unverified");
                assertThat(tags.get(AttributeKey.stringKey(REASON))).isEqualTo("no_provider_observation");
                assertThat(tags.get(AttributeKey.stringKey(TOTAL))).isEqualTo("26");
                assertThat(tags.get(AttributeKey.longKey("spring_ai.langfuse.usage.provider_total_tokens"))).isNull();
            }
        }
    }

    @Test
    void aFailedSubscriptionCannotDonateItsUsageToTheNextStream() {
        var exporter = InMemorySpanExporter.create();
        try (var provider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()) {
            var state = new SpringAiUsageValidation();
            state.beginStream();
            state.text();
            state.usage(VALID);
            state.failed();
            state.beginStream();
            state.complete();
            var span = provider.get("validation").spanBuilder("usage").startSpan();
            assertThat(state.finish(new Observation.Context(), span, new DefaultUsage(5, 3, 8))).isTrue();
            span.end();
            var tags = exporter.getFinishedSpanItems().get(0).getAttributes();
            assertThat(tags.get(AttributeKey.stringKey(REASON))).isEqualTo("ambiguous");
            assertThat(tags.get(AttributeKey.stringKey("langfuse.observation.completion_start_time"))).isNull();
            assertThat(tags.get(AttributeKey.stringKey(TOTAL))).isNull();
        }
    }

    @Test
    void comparesInputAndOutputSeparatelyAndRetainsRealZeros() {
        var counts = new SpringAiUsageValidation.Counts(0, 8, 8, null, null);
        assertThat(counts.complete()).isTrue();
        assertThat(counts.compare(new DefaultUsage(1, 7, 8))).isEqualTo("mismatch");
        assertThat(counts.compare(new DefaultUsage(0, 8, 8))).isEqualTo("matched");
        assertThat(counts.compare(null)).isEqualTo("unverified");
        assertThat(new SpringAiUsageValidation.Counts(null, 8, 8, null, null).complete()).isFalse();
        assertThat(new SpringAiUsageValidation.Counts(-1, 9, 8, null, null).complete()).isFalse();
    }

    @Test
    void dropSamplingDoesNotCreateState() {
        try (var provider = SdkTracerProvider.builder().setSampler(Sampler.alwaysOff()).build()) {
            var sdk = OpenTelemetrySdk.builder().setTracerProvider(provider).build();
            try (var lf = LangfuseOtel.externalBuilder(sdk).build()) {
                var registry = registry(sdk, lf);
                var context = ChatModelObservationContext.builder().provider("openai").prompt(new Prompt("private")).build();
                Observation.createNotStarted("chat", () -> context, registry)
                        .observe(() -> assertThat(SpringAiUsageValidation.from(registry.getCurrentObservation())).isNull());
            }
        }
    }

    private static ObservationRegistry registry(OpenTelemetrySdk sdk, LangfuseOtel lf) {
        var registry = ObservationRegistry.create();
        var tracer = new OtelTracer(sdk.getTracer("validation"), new OtelCurrentTraceContext(), event -> {});
        registry.observationConfig().observationHandler(new SpringAiNativeObservationHandler(tracer, lf, false, true));
        return registry;
    }
}
