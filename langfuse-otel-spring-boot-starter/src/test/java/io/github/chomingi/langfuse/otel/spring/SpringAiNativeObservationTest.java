package io.github.chomingi.langfuse.otel.spring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceRequest;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import io.github.chomingi.langfuse.otel.ContentRedactor;
import io.github.chomingi.langfuse.otel.ExceptionRedactor;
import io.github.chomingi.langfuse.otel.LangfuseContext;
import io.github.chomingi.langfuse.otel.LangfuseTraceContext;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.contextpropagation.ObservationThreadLocalAccessor;
import io.micrometer.tracing.Tracer;
import org.springframework.boot.actuate.autoconfigure.tracing.MicrometerTracingAutoConfiguration;
import io.micrometer.tracing.otel.bridge.OtelCurrentTraceContext;
import io.micrometer.tracing.otel.bridge.OtelTracer;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import java.util.Collection;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.actuate.autoconfigure.observation.ObservationAutoConfiguration;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SpringAiNativeObservationTest {

    private static final String SSE_CHUNK = """
            data: {"id":"chatcmpl-test","object":"chat.completion.chunk","created":1,"model":"gpt-4o-mini","choices":[{"index":0,"delta":{"role":"assistant","content":"synthetic response"},"finish_reason":null}]}

            """;
    private static final String SSE_END = """
            data: {"id":"chatcmpl-test","object":"chat.completion.chunk","created":1,"model":"gpt-4o-mini","choices":[{"index":0,"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":5,"completion_tokens":3,"total_tokens":8}}

            data: [DONE]

            """;

    enum Scenario { SYNC, STREAM, FAIL, CANCEL, CONCURRENT, BLOCK_UNSAFE_CONFIG, NATIVE_DISABLED, NOOP_REGISTRY,
        RESUBSCRIBE, RETRY, TIMEOUT, TELEMETRY_FAILURE }

    @Test
    void validatesProviderUsageOnTheNativeStreamWithoutAddingSpans() throws Exception {
        assertModelTrace("native-usage", 1, false, Scenario.STREAM, true);
    }

    @Test
    void cancelledEmptyDeltasDoNotProduceUsageOrFirstText() throws Exception {
        assertModelTrace("native-usage", 1, false, Scenario.CANCEL, false);
    }

    @Test
    void concurrentStreamsKeepTheirOwnProviderCounts() throws Exception {
        assertModelTrace("native-usage", 1, false, Scenario.CONCURRENT, true);
    }

    @Test
    void retryAfterProviderErrorStartsANewUsageCheck() throws Exception {
        assertModelTrace("native-usage", 2, false, Scenario.RETRY, false);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class ValidationModelConfiguration {
        @Bean
        ChatModel model(OpenAiApi api, ObservationRegistry registry) {
            return OpenAiChatModel.builder().openAiApi(api).observationRegistry(registry)
                    .defaultOptions(OpenAiChatOptions.builder().model("gpt-4o").streamUsage(true).build())
                    .build();
        }
    }

    @Test
    void resubscribingFinishesOneSpanPerSubscription() throws Exception {
        assertModelTrace("native", 2, false, Scenario.RESUBSCRIBE, true);
    }

    @Test
    void retryFinishesOneSpanPerAttemptUnderTheSameParent() throws Exception {
        assertModelTrace("native", 2, false, Scenario.RETRY, true);
    }

    @Test
    void timeoutCancelsAndFinishesOneSpanWithoutCapturingPartialOutput() throws Exception {
        assertModelTrace("native", 1, false, Scenario.TIMEOUT, true);
    }

    @Test
    void failingRedactorAndExporterDoNotBreakTheModelCall() throws Exception {
        assertModelTrace("native", 1, false, Scenario.TELEMETRY_FAILURE, true);
    }

    @Test
    void optInWithDisabledNativeObservationsFailsWithActionableError() throws Exception {
        assertModelTrace("native", 0, false, Scenario.NATIVE_DISABLED, false);
    }

    @Test
    void optInWithNoopRegistryFailsWithActionableError() throws Exception {
        assertModelTrace("native", 0, false, Scenario.NOOP_REGISTRY, false);
    }

    @Test
    void completesNativeStreamAndAppliesRedactor() throws Exception {
        assertModelTrace("native", 1, false, Scenario.STREAM, true);
    }

    @Test
    void failedStreamDoesNotLeakProviderErrorByDefault() throws Exception {
        assertModelTrace("native", 1, false, Scenario.FAIL, false);
    }

    @Test
    void failedStreamUsesExistingExceptionRedactorWhenOptedIn() throws Exception {
        assertModelTrace("native", 1, false, Scenario.FAIL, true);
    }

    @Test
    void cancellationEndsTheNativeSpanOnce() throws Exception {
        assertModelTrace("native", 1, false, Scenario.CANCEL, true);
    }

    @Test
    void concurrentRequestsDoNotMixParentTraceOrPrompt() throws Exception {
        assertModelTrace("native", 1, false, Scenario.CONCURRENT, true);
    }

    @Test
    void rejectsNativeSpringPromptLoggingRatherThanBypassingCapturePolicy() throws Exception {
        assertModelTrace("native", 0, false, Scenario.BLOCK_UNSAFE_CONFIG, false);
    }


    @Test
    void recordsOnlyOneModelSpanWhenSpringAiAlreadyObservesTheCall() throws Exception {
        assertModelTrace("native", 1);
    }

    @Test
    void legacyDecoratorRemainsTheDefault() throws Exception {
        assertModelTrace("default", 2);
    }

    @Test
    @EnabledIfSystemProperty(named = "langfuse.native.e2e", matches = "true")
    void nativeSpanIsReadableOnRealLangfuse() throws Exception {
        assertModelTrace("official", 1, true, Scenario.SYNC, false);
        assertModelTrace("default", 2, true, Scenario.SYNC, false);
        assertModelTrace("native", 1, true, Scenario.SYNC, true);
        assertModelTrace("native-stream", 1, true, Scenario.STREAM, true);
    }

    private void assertModelTrace(String mode, int expectedChildren) throws Exception {
        assertModelTrace(mode, expectedChildren, false, Scenario.SYNC, false);
    }

    private void assertModelTrace(String mode, int expectedChildren, boolean docker, Scenario scenario, boolean capture) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger calls = new AtomicInteger();
        boolean validate = mode.equals("native-usage");
        CountDownLatch cancelled = new CountDownLatch(1);
        server.createContext("/v1/chat/completions", exchange -> {
            int call = calls.incrementAndGet();
            String request = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (scenario == Scenario.FAIL || scenario == Scenario.RETRY && call == 1) {
                byte[] error = "{\"error\":{\"message\":\"synthetic provider secret\"}}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(400, error.length);
                try (var output = exchange.getResponseBody()) {
                    output.write(error);
                }
                return;
            }
            if (request.matches("(?s).*\"stream\"\\s*:\\s*true.*")) {
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                try (var output = exchange.getResponseBody()) {
                    if (validate && scenario == Scenario.CANCEL) {
                        // The model buffers two chunks. Do not let a final usage event race take(1).
                        output.write(SSE_CHUNK.replace("synthetic response", "").repeat(3).getBytes(StandardCharsets.UTF_8));
                        output.flush();
                        try {
                            cancelled.await(10, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return;
                    }
                    output.write(SSE_CHUNK.getBytes(StandardCharsets.UTF_8));
                    output.flush();
                    if (scenario == Scenario.CANCEL || scenario == Scenario.TIMEOUT) {
                        try {
                            Thread.sleep(1600);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    String end = SSE_END;
                    if (validate && scenario == Scenario.CONCURRENT) {
                        String prompt = new ObjectMapper().readTree(request).path("messages").get(0).path("content").asText();
                        int index = Integer.parseInt(prompt.substring(prompt.lastIndexOf(' ') + 1));
                        end = end.replace("prompt_tokens\":5", "prompt_tokens\":" + (5 + index))
                                .replace("total_tokens\":8", "total_tokens\":" + (8 + index));
                    }
                    output.write(end.getBytes(StandardCharsets.UTF_8));
                }
                return;
            }
            byte[] json = """
                    {"id":"chatcmpl-test","object":"chat.completion","created":1,"model":"gpt-4o-mini",
                    "choices":[{"index":0,"message":{"role":"assistant","content":"synthetic response"},
                    "finish_reason":"stop"}],"usage":{"prompt_tokens":5,"completion_tokens":3,"total_tokens":8}}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, json.length);
            try (var output = exchange.getResponseBody()) {
                output.write(json);
            }
        });
        BlockingQueue<byte[]> payloads = new LinkedBlockingQueue<>();
        server.createContext("/otel-proof", exchange -> {
            payloads.add(exchange.getRequestBody().readAllBytes());
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        InMemorySpanExporter exporter = InMemorySpanExporter.create();
        var providerBuilder = SdkTracerProvider.builder();
        String host = docker ? System.getenv("LANGFUSE_HOST") : null;
        String authorization = docker ? "Basic " + Base64.getEncoder().encodeToString(
                (System.getenv("LANGFUSE_PUBLIC_KEY") + ":" + System.getenv("LANGFUSE_SECRET_KEY"))
                        .getBytes(StandardCharsets.UTF_8)) : null;
        if (docker) {
            assertThat(URI.create(host).getScheme()).isEqualTo("https");
            assertThat(URI.create(host).getHost()).isEqualTo("127.0.0.1");
            providerBuilder.addSpanProcessor(SimpleSpanProcessor.create(OtlpHttpSpanExporter.builder()
                    .setEndpoint(host + "/api/public/otel/v1/traces")
                    .addHeader("Authorization", authorization)
                    .addHeader("x-langfuse-ingestion-version", "4")
                    .build()));
        }
        boolean wireProof = !docker && mode.startsWith("native")
                && (scenario == Scenario.STREAM || scenario == Scenario.FAIL);
        if (wireProof) {
            // Queue the wire export before the in-memory processor exposes the span as finished.
            providerBuilder.addSpanProcessor(BatchSpanProcessor.builder(OtlpHttpSpanExporter.builder()
                    .setEndpoint("http://127.0.0.1:" + server.getAddress().getPort() + "/otel-proof").build())
                    .setScheduleDelay(Duration.ofHours(1)).build());
        }
        providerBuilder.addSpanProcessor(SimpleSpanProcessor.create(exporter));
        AtomicInteger failingExports = new AtomicInteger();
        if (scenario == Scenario.TELEMETRY_FAILURE) {
            providerBuilder.addSpanProcessor(SimpleSpanProcessor.create(new SpanExporter() {
                @Override
                public CompletableResultCode export(Collection<SpanData> spans) {
                    failingExports.incrementAndGet();
                    throw new IllegalStateException("synthetic exporter outage");
                }

                @Override
                public CompletableResultCode flush() {
                    return CompletableResultCode.ofFailure();
                }

                @Override
                public CompletableResultCode shutdown() {
                    return CompletableResultCode.ofSuccess();
                }
            }));
        }
        try (SdkTracerProvider provider = providerBuilder.build()) {
            OpenTelemetry otel = OpenTelemetrySdk.builder().setTracerProvider(provider).build();
            ObservationRegistry registry = scenario == Scenario.NOOP_REGISTRY
                    ? ObservationRegistry.NOOP : ObservationRegistry.create();
            var micrometerTracer = new OtelTracer(otel.getTracer("micrometer"), new OtelCurrentTraceContext(), event -> {});

            var runner = new ApplicationContextRunner()
                    .withConfiguration(AutoConfigurations.of(ObservationAutoConfiguration.class, MicrometerTracingAutoConfiguration.class))
                    .withPropertyValues("langfuse.otel-mode=external")
                    .withBean(OpenTelemetry.class, () -> otel, bean -> bean.setDestroyMethodName(""))
                    .withBean(ObservationRegistry.class, () -> registry)
                    .withBean(Tracer.class, () -> micrometerTracer);
            java.util.function.Supplier<OpenAiApi> api = () -> OpenAiApi.builder()
                    .baseUrl("http://127.0.0.1:" + server.getAddress().getPort())
                    .apiKey("synthetic-test-key").build();
            if (validate) {
                runner = runner.withPropertyValues("langfuse.spring-ai.usage-validation=true")
                        .withBean(OpenAiApi.class, api)
                        .withUserConfiguration(ValidationModelConfiguration.class);
            } else {
                runner = runner.withBean(ChatModel.class, () -> OpenAiChatModel.builder()
                        .openAiApi(api.get()).observationRegistry(registry)
                        .defaultOptions(OpenAiChatOptions.builder().model("gpt-4o").streamUsage(true).build())
                        .build());
            }
            if (!mode.equals("official")) {
                runner = runner.withConfiguration(AutoConfigurations.of(
                        LangfuseOtelCoreAutoConfiguration.class, SpringAiAutoConfiguration.class));
            }
            if (mode.startsWith("native")) {
                runner = runner.withPropertyValues("langfuse.spring-ai.instrumentation=native");
            }
            if (capture) {
                runner = runner.withPropertyValues("langfuse.content.capture-input=true",
                                "langfuse.content.capture-output=true", "langfuse.exception.capture-message=true",
                                "langfuse.exception.capture-stack-trace=true")
                        .withBean(ContentRedactor.class, () -> (type, value) -> {
                            if (scenario == Scenario.TELEMETRY_FAILURE) {
                                throw new IllegalStateException("synthetic redactor outage");
                            }
                            return value.replace("synthetic", "[redacted]");
                        })
                        .withBean(ExceptionRedactor.class, () -> (type, value) -> "[redacted error]");
            }
            if (scenario == Scenario.BLOCK_UNSAFE_CONFIG) {
                runner.withPropertyValues("spring.ai.vectorstore.observations.log-query-response=true")
                        .run(context -> assertThat(context.getStartupFailure()).hasStackTraceContaining(
                                "Disable spring.ai.vectorstore.observations.log-query-response in native mode"));
                runner.withPropertyValues("spring.ai.chat.observations.log-prompt=true").run(context ->
                        assertThat(context.getStartupFailure()).hasRootCauseMessage(
                                "Disable spring.ai.chat.observations.log-prompt in native mode; configure Langfuse capture policies instead"));
                return;
            }
            if (scenario == Scenario.NATIVE_DISABLED) {
                runner.withPropertyValues("management.observations.enable.gen_ai.client.operation=false").run(context ->
                        assertThat(context.getStartupFailure()).hasRootCauseMessage(
                                "Native Spring AI instrumentation requires management.observations.enable.gen_ai.client.operation"
                                        + " to be enabled; use decorator mode to instrument without native observations"));
                return;
            }
            if (scenario == Scenario.NOOP_REGISTRY) {
                runner.run(context -> assertThat(context.getStartupFailure()).hasMessageContaining(
                        "Native Spring AI instrumentation requires an active Boot ObservationRegistry"));
                return;
            }
            runner.run(context -> {
                        assertThat(context).hasNotFailed();
                        ChatModel modelBean = context.getBean(ChatModel.class);
                        if (scenario == Scenario.CONCURRENT) {
                            var pool = Executors.newFixedThreadPool(4);
                            try {
                                List<Future<SpanData>> futures = java.util.stream.IntStream.range(0, 12)
                                        .mapToObj(i -> pool.submit(() -> traceRequest(registry, modelBean, "synthetic " + i,
                                                Scenario.STREAM, exporter))).toList();
                                for (int i = 0; i < futures.size(); i++) {
                                    SpanData child = futures.get(i).get(10, TimeUnit.SECONDS);
                                    if (validate) assertStreamUsage(child, 8L + i);
                                    assertThat(child.getAttributes().get(AttributeKey.stringKey("user.id")))
                                            .isEqualTo("fixture-user-" + i);
                                    assertThat(child.getAttributes().get(AttributeKey.stringKey("session.id")))
                                            .isEqualTo("fixture-session-" + i);
                                    assertNoRawContent(child);
                                    assertThat(child.getAttributes().get(AttributeKey.stringKey("langfuse.observation.input")))
                                            .isEqualTo("[redacted] " + i);
                                }
                                assertThat(exporter.getFinishedSpanItems()).hasSize(24);
                            } finally {
                                pool.shutdownNow();
                            }
                            return;
                        }
                        Span root;
                        if (scenario == Scenario.SYNC || scenario == Scenario.TELEMETRY_FAILURE) {
                            root = otel.getTracer("test").spanBuilder("request-root").startSpan();
                            try (Scope ignored = root.makeCurrent();
                                    Scope langfuseScope = LangfuseContext.makeCurrent(
                                            LangfuseTraceContext.builder().userId("synthetic-user").build())) {
                                assertThat(modelBean.call(new Prompt("synthetic input"))
                                        .getResult().getOutput().getText()).isEqualTo("synthetic response");
                            } finally {
                                root.end();
                            }
                        } else {
                            if (scenario == Scenario.RETRY || scenario == Scenario.RESUBSCRIBE) {
                                List<SpanData> children = traceRequests(registry, modelBean, "synthetic input", scenario, exporter, 2);
                                assertThat(calls).hasValue(2);
                                assertThat(children).extracting(SpanData::getSpanId).doesNotHaveDuplicates();
                                assertThat(exporter.getFinishedSpanItems()).hasSize(3);
                                assertThat(children.stream().filter(span -> span.getStatus().getStatusCode()
                                        == StatusCode.ERROR).count()).isEqualTo(scenario == Scenario.RETRY ? 1 : 0);
                                children.forEach(SpringAiNativeObservationTest::assertNoRawContent);
                                if (validate) {
                                    for (SpanData attempt : children) {
                                        assertStreamUsage(attempt,
                                                attempt.getStatus().getStatusCode() == StatusCode.ERROR ? null : 8L);
                                    }
                                }
                                return;
                            }
                            SpanData child = traceRequest(registry, modelBean, "synthetic input", scenario, exporter);
                            assertThat(exporter.getFinishedSpanItems()).hasSize(2);
                            assertThat(child.getAttributes().get(AttributeKey.stringKey("langfuse.observation.type")))
                                    .isEqualTo("generation");
                            assertNoRawContent(child);
                            if (validate) {
                                assertStreamUsage(child, scenario == Scenario.CANCEL ? null : 8L);
                                if (scenario == Scenario.CANCEL) {
                                    assertThat(child.getAttributes().get(AttributeKey.stringKey(
                                            "langfuse.observation.status_message")))
                                            .as("validation reason %s", child.getAttributes().get(
                                                    AttributeKey.stringKey("spring_ai.langfuse.usage.reason")))
                                            .isEqualTo("cancelled");
                                }
                            }
                            if (scenario == Scenario.FAIL) {
                                assertThat(child.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
                                assertThat(child.getEvents().toString()).doesNotContain("synthetic provider secret",
                                        "exception.stacktrace=" + System.lineSeparator());
                                if (capture) {
                                    assertThat(child.getEvents().toString()).contains("[redacted error]");
                                }
                            }
                            if (scenario == Scenario.CANCEL || scenario == Scenario.TIMEOUT) {
                                assertThat(child.getAttributes().get(AttributeKey.stringKey("langfuse.observation.output")))
                                        .isNull();
                            }
                            if (scenario == Scenario.STREAM) {
                                assertThat(child.getAttributes().get(AttributeKey.stringKey("langfuse.observation.output")))
                                        .isEqualTo("[redacted] response");
                            }
                            if (wireProof) {
                                assertThat(provider.forceFlush().join(10, TimeUnit.SECONDS).isSuccess()).isTrue();
                                assertWirePayload(payloads, child, scenario, capture);
                            }
                            if (docker) {
                                assertThat(provider.forceFlush().join(10, TimeUnit.SECONDS).isSuccess()).isTrue();
                                verifyLangfuse(host, authorization, child.getTraceId(), child.getParentSpanId(),
                                        mode, expectedChildren);
                            }
                            return;
                        }
                        List<SpanData> spans = exporter.getFinishedSpanItems();
                        System.out.println(mode + " trace: " + spans.stream()
                                .map(s -> s.getInstrumentationScopeInfo().getName() + ":" + s.getName()
                                        + " <- " + (s.getParentSpanId().equals(root.getSpanContext().getSpanId())
                                                ? "request-root" : s.getParentSpanContext().isValid() ? "other" : "none"))
                                .toList());
                        assertThat(spans).filteredOn(span -> !span.getName().equals("request-root"))
                                .hasSize(expectedChildren);
                        if (mode.startsWith("native")) {
                            SpanData model = spans.stream()
                                    .filter(s -> s.getInstrumentationScopeInfo().getName().equals("micrometer"))
                                    .findFirst().orElseThrow();
                            assertThat(model.getTraceId()).isEqualTo(root.getSpanContext().getTraceId());
                            assertThat(model.getAttributes().get(AttributeKey.stringKey("user.id")))
                                    .isEqualTo("synthetic-user");
                            assertThat(model.getParentSpanId()).isEqualTo(root.getSpanContext().getSpanId());
                            assertThat(model.getAttributes().get(AttributeKey.stringKey("langfuse.observation.type")))
                                    .isEqualTo("generation");
                            assertThat(model.getAttributes().get(AttributeKey.stringKey("langfuse.observation.usage_details")))
                                    .isEqualTo("{\"input\":5,\"output\":3,\"total\":8}");
                            assertThat(model.getAttributes().get(AttributeKey.stringKey("langfuse.observation.model.name")))
                                    .isEqualTo("gpt-4o-mini");
                            assertThat(model.getAttributes().asMap().values())
                                    .doesNotContain("synthetic input", "synthetic response");
                        }
                        if (scenario == Scenario.TELEMETRY_FAILURE) {
                            SpanData model = spans.stream().filter(span -> !span.getName().equals("request-root"))
                                    .findFirst().orElseThrow();
                            assertThat(failingExports).hasValue(2);
                            assertThat(model.getAttributes().get(AttributeKey.stringKey("langfuse.observation.input"))).isNull();
                            assertThat(model.getAttributes().get(AttributeKey.stringKey("langfuse.observation.output"))).isNull();
                            assertNoRawContent(model);
                        }
                        if (docker) {
                            assertThat(provider.forceFlush().join(10, TimeUnit.SECONDS).isSuccess()).isTrue();
                            verifyLangfuse(host, authorization, root.getSpanContext().getTraceId(),
                                    root.getSpanContext().getSpanId(), mode, expectedChildren);
                        }
                    });
            if (!docker) {
                otel.getTracer("test").spanBuilder("sdk-still-open").startSpan().end();
                assertThat(exporter.getFinishedSpanItems()).anyMatch(s -> s.getName().equals("sdk-still-open"));
            }
        } finally {
            cancelled.countDown();
            server.stop(0);
        }
    }

    private static void assertStreamUsage(SpanData span, Long expectedTotal) {
        var attributes = span.getAttributes();
        assertThat(attributes.get(AttributeKey.longKey("spring_ai.langfuse.provider.attempts"))).isEqualTo(1L);
        assertThat(attributes.get(AttributeKey.stringKey("spring_ai.langfuse.usage.validation")))
                .isEqualTo(expectedTotal == null ? "unverified" : "matched");
        assertThat(attributes.get(AttributeKey.longKey("spring_ai.langfuse.usage.provider_total_tokens")))
                .isEqualTo(expectedTotal);
        String first = attributes.get(AttributeKey.stringKey("langfuse.observation.completion_start_time"));
        if (expectedTotal == null) {
            assertThat(first).isNull();
        } else {
            assertThat(Instant.parse(first)).isNotNull();
        }
    }

    private static void assertWirePayload(BlockingQueue<byte[]> payloads, SpanData child,
                                          Scenario scenario, boolean capture) throws Exception {
        // Force-flush completes the exporter, then drain all received batches irrespective of request count.
        List<byte[]> snapshot = new ArrayList<>();
        payloads.drainTo(snapshot);
        var wireSpans = new ArrayList<io.opentelemetry.proto.trace.v1.Span>();
        StringBuilder decoded = new StringBuilder();
        for (byte[] bytes : snapshot) {
            var request = ExportTraceServiceRequest.parseFrom(bytes);
            decoded.append(request);
            for (var resource : request.getResourceSpansList()) {
                for (var scope : resource.getScopeSpansList()) {
                    wireSpans.addAll(scope.getSpansList());
                }
            }
        }
        HexFormat hex = HexFormat.of();
        assertThat(wireSpans).extracting(s -> hex.formatHex(s.getSpanId().toByteArray()))
                .containsExactlyInAnyOrder(child.getParentSpanId(), child.getSpanId());
        assertThat(wireSpans).allSatisfy(span ->
                assertThat(hex.formatHex(span.getTraceId().toByteArray())).isEqualTo(child.getTraceId()));
        var generation = wireSpans.stream()
                .filter(span -> hex.formatHex(span.getSpanId().toByteArray()).equals(child.getSpanId()))
                .findFirst().orElseThrow();
        assertThat(hex.formatHex(generation.getParentSpanId().toByteArray())).isEqualTo(child.getParentSpanId());
        assertThat(decoded.toString()).doesNotContain("synthetic input", "synthetic response",
                "synthetic provider secret", "synthetic-test-key");
        if (capture && scenario == Scenario.STREAM) {
            assertThat(generation.getAttributesList().toString()).contains("[redacted] input", "[redacted] response");
        } else if (capture && scenario == Scenario.FAIL) {
            assertThat(generation.getEventsList().toString()).contains("[redacted error]");
        } else {
            assertThat(decoded.toString()).doesNotContain("exception.message", "exception.stacktrace");
        }
    }

    private static void assertNoRawContent(SpanData span) {
        assertThat(span.getAttributes().toString()).doesNotContain("synthetic input", "synthetic response",
                "synthetic provider secret", "gen_ai.prompt", "gen_ai.completion", "gen_ai.input.messages",
                "gen_ai.output.messages");
        assertThat(span.getStatus().getDescription()).doesNotContain("synthetic provider secret");
        span.getEvents().forEach(event -> assertThat(event.getAttributes().toString())
                .doesNotContain("synthetic input", "synthetic response", "synthetic provider secret"));
    }

    private static SpanData traceRequest(ObservationRegistry registry, ChatModel model, String prompt,
                                         Scenario scenario, InMemorySpanExporter exporter) {
        return traceRequests(registry, model, prompt, scenario, exporter, 1).get(0);
    }

    private static List<SpanData> traceRequests(ObservationRegistry registry, ChatModel model, String prompt,
                                     Scenario scenario, InMemorySpanExporter exporter, int expected) {
        Observation parent = Observation.start("request-root", registry);
        String traceId;
        String parentId;
        try (Observation.Scope scope = parent.openScope();
                Scope metadataScope = LangfuseContext.makeCurrent(LangfuseTraceContext.builder()
                        .userId("fixture-user-" + prompt.substring(prompt.lastIndexOf(' ') + 1))
                        .sessionId("fixture-session-" + prompt.substring(prompt.lastIndexOf(' ') + 1)).build())) {
            traceId = Span.current().getSpanContext().getTraceId();
            parentId = Span.current().getSpanContext().getSpanId();
            var stream = model.stream(new Prompt(prompt));
            var request = stream.contextWrite(context -> context.put(ObservationThreadLocalAccessor.KEY, parent));
            switch (scenario) {
                case FAIL -> assertThatThrownBy(() -> request.blockLast(Duration.ofSeconds(8)))
                        .isInstanceOf(RuntimeException.class);
                case TIMEOUT -> assertThatThrownBy(() -> request.timeout(Duration.ofMillis(500))
                        .blockLast(Duration.ofSeconds(8))).hasRootCauseInstanceOf(java.util.concurrent.TimeoutException.class);
                case RESUBSCRIBE -> {
                    assertThat(request.collectList().block(Duration.ofSeconds(8))).isNotEmpty();
                    assertThat(request.collectList().block(Duration.ofSeconds(8))).isNotEmpty();
                }
                case RETRY -> assertThat(stream.retry(1).contextWrite(context -> context.put(ObservationThreadLocalAccessor.KEY, parent)).collectList().block(Duration.ofSeconds(8))).isNotEmpty();
                default -> assertThat((scenario == Scenario.CANCEL ? request.take(1) : request)
                        .collectList().block(Duration.ofSeconds(8))).isNotEmpty();
            }
        } finally {
            parent.stop();
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            var children = exporter.getFinishedSpanItems().stream()
                    .filter(span -> span.getTraceId().equals(traceId) && span.getParentSpanId().equals(parentId))
                    .toList();
            if (children.size() >= expected) {
                assertThat(children).hasSize(expected);
                return children;
            }
            java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
        }
        throw new AssertionError("Expected native streaming spans did not end under the request parent: " + scenario);
    }

    private static void verifyLangfuse(String host, String authorization, String traceId, String rootId, String mode,
                                       int expectedChildren) throws Exception {
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        HttpRequest request = HttpRequest.newBuilder(URI.create(host + "/api/public/v2/observations?traceId="
                        + traceId + "&fields=core,basic,io,model,usage"))
                .header("Authorization", authorization).timeout(Duration.ofSeconds(5)).build();
        ObjectMapper json = new ObjectMapper();
        for (int attempt = 0; attempt < 30; attempt++) {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(200);
            JsonNode rows = json.readTree(response.body()).path("data");
            if (rows.size() < expectedChildren + 1) {
                Thread.sleep(1000);
                continue;
            }
            assertThat(rows).hasSize(expectedChildren + 1);
            int generations = 0;
            int input = 0;
            int output = 0;
            for (JsonNode row : rows) {
                if (!row.path("type").asText().equals("GENERATION")) {
                    continue;
                }
                generations++;
                input += row.path("usageDetails").path("input").asInt();
                output += row.path("usageDetails").path("output").asInt();
                if (mode.startsWith("native")) {
                    assertThat(row.path("parentObservationId").asText()).isEqualTo(rootId);
                    assertThat(row.path("input").asText()).isEqualTo("[redacted] input");
                    assertThat(row.path("output").asText()).isEqualTo("[redacted] response");
                }
            }
            var evidence = json.createObjectNode().put("case", mode).put("traceId", traceId)
                    .put("rootObservationId", rootId).put("observationCount", rows.size())
                    .put("generations", generations).put("inputTokens", input).put("outputTokens", output);
            var observations = evidence.putArray("observations");
            for (JsonNode row : rows) {
                var observation = observations.addObject().put("id", row.path("id").asText())
                        .put("name", row.path("name").asText()).put("type", row.path("type").asText())
                        .put("parentId", row.path("parentObservationId").asText(null))
                        .put("inputMasking", maskingResult(row.path("input"), "[redacted] input"))
                        .put("outputMasking", maskingResult(row.path("output"), "[redacted] response"));
                observation.set("usage", row.path("usageDetails").isMissingNode()
                        ? json.createObjectNode() : row.path("usageDetails"));
            }
            System.out.println("P0_EVIDENCE " + json.writeValueAsString(evidence));
            assertThat(generations).isEqualTo(expectedChildren);
            assertThat(input).isEqualTo(5 * expectedChildren);
            assertThat(output).isEqualTo(3 * expectedChildren);
            return;
        }
        throw new AssertionError("Expected observations were not ingested: " + mode);
    }
    private static String maskingResult(JsonNode value, String masked) {
        return value.isMissingNode() || value.isNull() ? "absent"
                : value.asText().equals(masked) ? "masked" : "unexpected";
    }
}
