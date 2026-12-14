package io.github.chomingi.langfuse.otel.spring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import io.github.chomingi.langfuse.otel.ContentRedactor;
import io.github.chomingi.langfuse.otel.ExceptionRedactor;
import io.github.chomingi.langfuse.otel.LangfuseContext;
import io.github.chomingi.langfuse.otel.LangfuseTraceContext;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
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
import io.opentelemetry.sdk.trace.data.SpanData;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.actuate.autoconfigure.observation.ObservationAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Base64;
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

    enum Scenario { SYNC, STREAM, FAIL, CANCEL, CONCURRENT, BLOCK_UNSAFE_CONFIG }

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
        server.createContext("/v1/chat/completions", exchange -> {
            String request = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (scenario == Scenario.FAIL) {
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
                    output.write(SSE_CHUNK.getBytes(StandardCharsets.UTF_8));
                    output.flush();
                    if (scenario == Scenario.CANCEL) {
                        try {
                            Thread.sleep(1000);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    output.write(SSE_END.getBytes(StandardCharsets.UTF_8));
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
        server.start();
        InMemorySpanExporter exporter = InMemorySpanExporter.create();
        var providerBuilder = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter));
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
        try (SdkTracerProvider provider = providerBuilder.build()) {
            OpenTelemetry otel = OpenTelemetrySdk.builder().setTracerProvider(provider).build();
            ObservationRegistry registry = ObservationRegistry.create();
            var micrometerTracer = new OtelTracer(otel.getTracer("micrometer"), new OtelCurrentTraceContext(), event -> {});

            var runner = new ApplicationContextRunner()
                    .withConfiguration(AutoConfigurations.of(ObservationAutoConfiguration.class, MicrometerTracingAutoConfiguration.class))
                    .withPropertyValues("langfuse.otel-mode=external")
                    .withBean(OpenTelemetry.class, () -> otel, bean -> bean.setDestroyMethodName(""))
                    .withBean(ObservationRegistry.class, () -> registry)
                    .withBean(Tracer.class, () -> micrometerTracer)
                    .withBean(ChatModel.class, () -> OpenAiChatModel.builder()
                            .openAiApi(OpenAiApi.builder()
                                    .baseUrl("http://127.0.0.1:" + server.getAddress().getPort())
                                    .apiKey("synthetic-test-key").build())
                            .observationRegistry(registry)
                            .defaultOptions(OpenAiChatOptions.builder().model("gpt-4o").streamUsage(true).build())
                            .build());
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
                        .withBean(ContentRedactor.class, () -> (type, value) -> value.replace("synthetic", "[redacted]"))
                        .withBean(ExceptionRedactor.class, () -> (type, value) -> "[redacted error]");
            }
            if (scenario == Scenario.BLOCK_UNSAFE_CONFIG) {
                runner.withPropertyValues("spring.ai.chat.observations.log-prompt=true").run(context ->
                        assertThat(context.getStartupFailure()).hasRootCauseMessage(
                                "Disable spring.ai.chat.observations.log-prompt in native mode; configure Langfuse capture policies instead"));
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
                        if (scenario == Scenario.SYNC) {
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
                            SpanData child = traceRequest(registry, modelBean, "synthetic input", scenario, exporter);
                            assertThat(exporter.getFinishedSpanItems()).hasSize(2);
                            assertThat(child.getAttributes().get(AttributeKey.stringKey("langfuse.observation.type")))
                                    .isEqualTo("generation");
                            assertThat(child.getAttributes().toString()).doesNotContain("synthetic input", "synthetic response");
                            if (scenario == Scenario.FAIL) {
                                assertThat(child.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
                                assertThat(child.getEvents().toString()).doesNotContain("synthetic provider secret",
                                        "exception.stacktrace=" + System.lineSeparator());
                                if (capture) {
                                    assertThat(child.getEvents().toString()).contains("[redacted error]");
                                }
                            }
                            if (scenario == Scenario.CANCEL) {
                                assertThat(child.getAttributes().get(AttributeKey.stringKey("langfuse.observation.output")))
                                        .isNull();
                            }
                            if (scenario == Scenario.STREAM) {
                                assertThat(child.getAttributes().get(AttributeKey.stringKey("langfuse.observation.output")))
                                        .isEqualTo("[redacted] response");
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
            server.stop(0);
        }
    }
    private static SpanData traceRequest(ObservationRegistry registry, ChatModel model, String prompt,
                                         Scenario scenario, InMemorySpanExporter exporter) {
        Observation parent = Observation.start("request-root", registry);
        String traceId;
        String parentId;
        try (Observation.Scope scope = parent.openScope()) {
            traceId = Span.current().getSpanContext().getTraceId();
            parentId = Span.current().getSpanContext().getSpanId();
            var stream = model.stream(new Prompt(prompt));
            if (scenario == Scenario.FAIL) {
                assertThatThrownBy(() -> stream.blockLast(Duration.ofSeconds(8))).isInstanceOf(RuntimeException.class);
            } else {
                var terminal = scenario == Scenario.CANCEL ? stream.take(1) : stream;
                assertThat(terminal.collectList().block(Duration.ofSeconds(8))).isNotEmpty();
            }
        } finally {
            parent.stop();
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            var children = exporter.getFinishedSpanItems().stream()
                    .filter(span -> span.getTraceId().equals(traceId) && span.getParentSpanId().equals(parentId))
                    .toList();
            if (!children.isEmpty()) {
                assertThat(children).hasSize(1);
                return children.get(0);
            }
            java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
        }
        throw new AssertionError("Native streaming span did not end under the request parent");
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
            System.out.printf("Langfuse readback %s: generations=%d, input=%d, output=%d%n",
                    mode, generations, input, output);
            assertThat(generations).isEqualTo(expectedChildren);
            assertThat(input).isEqualTo(5 * expectedChildren);
            assertThat(output).isEqualTo(3 * expectedChildren);
            return;
        }
        throw new AssertionError("Expected observations were not ingested: " + mode);
    }
}
