package io.github.chomingi.langfuse.otel.spring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.github.chomingi.langfuse.otel.ContentRedactor;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.otel.bridge.OtelCurrentTraceContext;
import io.micrometer.tracing.otel.bridge.OtelTracer;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceRequest;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.boot.actuate.autoconfigure.observation.ObservationAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.tracing.MicrometerTracingAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static io.github.chomingi.langfuse.otel.spring.SpringAiNativeRagWorkflowTest.clientBuilder;
import static io.github.chomingi.langfuse.otel.spring.SpringAiNativeRagWorkflowTest.dockerAuth;
import static io.github.chomingi.langfuse.otel.spring.SpringAiNativeRagWorkflowTest.dockerHost;
import static org.assertj.core.api.Assertions.assertThat;

class SpringAiNativeModelTelemetryTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String MEMORY_ID = "p13-conversation-marker@example.invalid";
    private static final String ID_ATTRIBUTE = "spring.ai.chat.client.conversation.id";
    private static final String ALIAS = "synthetic-model-alias";
    private static final String REVISION = "synthetic-model-revision";

    @Test
    void providerOmittingUsageDoesNotExportSyntheticZeros() throws IOException {
        var proof = run(true, false, null, "omit-usage");
        assertThat(proof.spans()).filteredOn(span -> span.getName().startsWith("chat ")).hasSize(2)
                .allSatisfy(span -> assertThat(span.getAttributes().asMap().keySet().stream()
                        .map(AttributeKey::getKey)).noneMatch(k -> k.startsWith("gen_ai.usage.")
                        || k.equals("langfuse.observation.usage_details")));
        assertThat(proof.wire()).doesNotContain("gen_ai.usage.", "langfuse.observation.usage_details");
    }

    @Test
    void explicitSessionAndUserRemainUnchangedWhileChatMemoryKeyIsOmitted() throws IOException {
        var proof = run(true, false, null, "explicit-identity");
        assertPrivacy(proof, true);
        assertThat(proof.spans()).filteredOn(span -> span.getName().startsWith("chat ")).hasSize(2)
                .allSatisfy(span -> {
                    assertThat(value(span, "session.id")).isEqualTo("opaque-fixture-session");
                    assertThat(value(span, "user.id")).isEqualTo("opaque-fixture-user");
                });
    }

    @Test
    void officialStarterRetainsTheRawConversationMetadata() throws IOException {
        assertPrivacy(run(false, false), false);
    }

    @Test
    void nativeOtlpOmitsRawConversationMetadataWithoutChangingChatMemory() throws IOException {
        assertPrivacy(run(true, false), true);
    }

    @Test
    void nativeOpenAiUsageKeepsDetailBucketsExclusive() throws IOException {
        assertRichUsage(run(true, false, true), true);
    }

    @Test
    void whenInternalToolExecutionIsEnabledRichUsageIsNotClaimed() throws IOException {
        assertRichUsage(run(true, false, false), false);
    }

    private static void assertRichUsage(Proof proof, boolean detailed) {
        assertThat(proof.spans()).filteredOn(span -> span.getName().startsWith("chat ")).hasSize(2)
                .allSatisfy(span -> assertThat(value(span, "langfuse.observation.usage_details"))
                        .isEqualTo(detailed ? "{\"input\":600,\"output\":300,\"total\":1500,"
                                + "\"input_cached_tokens\":400,\"output_reasoning_tokens\":200}"
                                : "{\"input\":1000,\"output\":500,\"total\":1500}"));
    }

    @Test
    void structuredCaptureIsValidJsonAndDoesNotLeakOriginalMessages() throws IOException {
        assertStructured(run(true, false, null, "masked"));
    }

    @Test
    void invalidOrFailingRedactorOmitsStructuredMessages() throws IOException {
        for (String redaction : List.of("malformed", "throws")) {
            var proof = run(true, false, null, redaction);
            assertThat(proof.spans()).filteredOn(span -> span.getName().startsWith("chat ")).hasSize(2)
                    .allSatisfy(span -> {
                        assertThat(value(span, "langfuse.observation.input")).isNull();
                        assertThat(value(span, "langfuse.observation.output")).isNull();
                    });
            assertThat(proof.wire()).doesNotContain("fixture-first-turn", "fixture-reply");
        }
    }

    private static void assertStructured(Proof proof) {
        assertThat(proof.wire()).doesNotContain("fixture-first-turn", "fixture-reply", MEMORY_ID);
        assertThat(proof.spans()).filteredOn(span -> span.getName().startsWith("chat ")).hasSize(2)
                .allSatisfy(span -> {
                    JsonNode input = JSON.readTree(value(span, "langfuse.observation.input"));
                    JsonNode output = JSON.readTree(value(span, "langfuse.observation.output"));
                    assertThat(input.isArray()).isTrue();
                    assertThat(input.get(0).path("role").asText()).isEqualTo("system");
                    assertThat(input.get(input.size() - 1).path("role").asText()).isEqualTo("user");
                    assertThat(input.get(input.size() - 1).path("parts").get(0).path("text").asText())
                            .startsWith("masked-");
                    assertThat(output.isArray()).isTrue();
                    assertThat(output.get(0).path("role").asText()).isEqualTo("assistant");
                    assertThat(output.get(0).path("choice").asInt(-1)).isZero();
                    assertThat(output.get(0).path("finish_reason").asText()).isEqualTo("STOP");
                    assertThat(output.get(0).path("parts").get(0).path("text").asText()).isEqualTo("masked-reply");
                });
    }

    @Test
    @EnabledIfSystemProperty(named = "langfuse.rich.e2e", matches = "true")
    void conversationMetadataIsVerifiedOnRealLangfuse() throws Exception {
        createSyntheticModelPricing();
        verifyReadBack(run(false, true), false, false);
        verifyReadBack(run(true, true), true, false);
        verifyReadBack(run(true, true, true), true, true);
        var structured = run(true, true, null, "masked");
        assertStructured(structured);
        verifyReadBack(structured, true, false);
        verifyCandidateReadBack(run(true, true, null, "omit-usage"), true);
        verifyCandidateReadBack(run(true, true, null, "explicit-identity"), false);
    }

    private static void assertPrivacy(Proof proof, boolean protectedMode) {
        if (protectedMode) {
            assertThat(proof.wire().contains(MEMORY_ID)).as("raw ChatMemory key in OTLP").isFalse();
            assertThat(proof.wire()).doesNotContain("unsafe-response-id@example.invalid", "private-stop-sequence");
        } else {
            assertThat(proof.wire()).contains(ID_ATTRIBUTE, MEMORY_ID, "unsafe-response-id@example.invalid",
                    "private-stop-sequence");
        }
    }

    private static void verifyReadBack(Proof proof, boolean protectedMode, boolean detailed) throws Exception {
        assertPrivacy(proof, protectedMode);
        var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        for (String traceId : proof.spans().stream().map(SpanData::getTraceId).distinct().toList()) {
            var request = HttpRequest.newBuilder(URI.create(dockerHost() + "/api/public/v2/observations?traceId="
                            + traceId + "&fields=core,basic,io,metadata,model,usage"
                            + "&expandMetadata=attributes." + ID_ATTRIBUTE))
                    .header("Authorization", dockerAuth()).timeout(Duration.ofSeconds(5)).build();
            List<SpanData> expected = proof.spans().stream().filter(s -> s.getTraceId().equals(traceId)).toList();
            JsonNode rows = null;
            for (int attempt = 0; attempt < 30; attempt++) {
                var response = client.send(request, HttpResponse.BodyHandlers.ofString());
                assertThat(response.statusCode()).isEqualTo(200);
                rows = JSON.readTree(response.body()).path("data");
                if (rows.size() >= expected.size()) {
                    assertThat(response.body().contains(MEMORY_ID)).isEqualTo(!protectedMode);
                    if (protectedMode) {
                        assertThat(response.body()).doesNotContain("unsafe-response-id@example.invalid", "private-stop-sequence");
                    }
                    break;
                }
                TimeUnit.SECONDS.sleep(1);
            }
            assertThat(rows).isNotNull().hasSize(expected.size());
            boolean sawExactKey = false;
            for (JsonNode row : rows) {
                var span = expected.stream().filter(s -> s.getSpanId().equals(row.path("id").asText()))
                        .findFirst().orElseThrow();
                assertThat(row.path("parentObservationId").asText(null))
                        .isEqualTo(span.getParentSpanContext().isValid() ? span.getParentSpanId() : null);
                sawExactKey |= MEMORY_ID.equals(row.path("metadata").path("attributes." + ID_ATTRIBUTE).asText());
                if (span.getName().startsWith("chat ")) {
                    assertThat(row.path("model").asText()).isEqualTo(REVISION);
                    String expectedInput = value(span, "langfuse.observation.input");
                    if (expectedInput != null) {
                        // Observations API v2 returns I/O as raw JSON strings. One parse must yield an array.
                        assertThat(JSON.readTree(row.path("input").asText())).isEqualTo(JSON.readTree(expectedInput));
                        JsonNode output = JSON.readTree(row.path("output").asText());
                        assertThat(output.isArray()).isTrue();
                        assertThat(output.get(0).path("finish_reason").asText()).isEqualTo("STOP");
                        assertThat(responseHasUnmaskedStructuredContent(rows)).isFalse();
                    }
                    JsonNode usage = row.path("usageDetails");
                    assertThat(usage.path("total").asInt(-1)).isEqualTo(detailed ? 1500 : 8);
                    if (detailed) {
                        assertThat(usage.path("input").asInt(-1)).isEqualTo(600);
                        assertThat(usage.path("output").asInt(-1)).isEqualTo(300);
                        assertThat(usage.path("input_cached_tokens").asInt(-1)).isEqualTo(400);
                        assertThat(usage.path("output_reasoning_tokens").asInt(-1)).isEqualTo(200);
                        JsonNode costs = row.path("costDetails");
                        assertThat(costs.path("input").asDouble(-1)).isCloseTo(0.0012, org.assertj.core.data.Offset.offset(1e-9));
                        assertThat(costs.path("output").asDouble(-1)).isCloseTo(0.0024, org.assertj.core.data.Offset.offset(1e-9));
                        assertThat(costs.path("input_cached_tokens").asDouble(-1)).isCloseTo(0.0004, org.assertj.core.data.Offset.offset(1e-9));
                        assertThat(costs.path("output_reasoning_tokens").asDouble(-1)).isCloseTo(0.0008, org.assertj.core.data.Offset.offset(1e-9));
                        assertThat(row.path("totalCost").asDouble(-1)).isCloseTo(0.0048, org.assertj.core.data.Offset.offset(1e-9));
                    }
                }
            }
            assertThat(sawExactKey).isEqualTo(!protectedMode);

            System.out.printf("P1_RICH_EVIDENCE mode=%s traceId=%s spans=%d rawConversationMetadata=%s chatTokens=%d%n",
                    detailed ? "native-rich" : protectedMode ? "native" : "official",
                    traceId, rows.size(), sawExactKey, detailed ? 1500 : 8);
        }
    }

    private static void verifyCandidateReadBack(Proof proof, boolean omitUsage) throws Exception {
        assertPrivacy(proof, true);
        var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        for (var span : proof.spans().stream().filter(s -> s.getName().startsWith("chat ")).toList()) {
            var request = HttpRequest.newBuilder(URI.create(dockerHost() + "/api/public/v2/observations?traceId="
                            + span.getTraceId() + "&fields=core,basic,metadata,usage,model"))
                    .header("Authorization", dockerAuth()).timeout(Duration.ofSeconds(5)).build();
            JsonNode stored = null;
            for (int attempt = 0; attempt < 30 && stored == null; attempt++) {
                var response = client.send(request, HttpResponse.BodyHandlers.ofString());
                assertThat(response.statusCode()).isEqualTo(200);
                for (JsonNode row : JSON.readTree(response.body()).path("data")) {
                    if (span.getSpanId().equals(row.path("id").asText())) {
                        stored = row;
                        break;
                    }
                }
                if (stored == null) TimeUnit.SECONDS.sleep(1);
            }
            assertThat(stored).isNotNull();
            assertThat(stored.toString()).doesNotContain(MEMORY_ID);
            if (omitUsage) {
                JsonNode usage = stored.path("usageDetails");
                assertThat(usage.has("input") || usage.has("output") || usage.has("total")).isFalse();
            } else {
                assertThat(stored.path("sessionId").asText()).isEqualTo("opaque-fixture-session");
                assertThat(stored.path("userId").asText()).isEqualTo("opaque-fixture-user");
            }
            System.out.printf("P1_REVIEW_EVIDENCE case=%s traceId=%s spanId=%s%n",
                    omitUsage ? "usage-not-invented" : "explicit-identifiers-preserved",
                    span.getTraceId(), span.getSpanId());
        }
    }

    private static void createSyntheticModelPricing() throws Exception {
        var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        var listing = HttpRequest.newBuilder(URI.create(dockerHost() + "/api/public/models?scope=PROJECT"))
                .header("Authorization", dockerAuth()).timeout(Duration.ofSeconds(5)).build();
        var listed = client.send(listing, HttpResponse.BodyHandlers.ofString());
        assertThat(listed.statusCode()).isEqualTo(200);
        for (JsonNode model : JSON.readTree(listed.body()).path("data")) {
            if (REVISION.equals(model.path("modelName").asText())) {
                return;
            }
        }
        var request = HttpRequest.newBuilder(URI.create(dockerHost() + "/api/public/models"))
                .header("Authorization", dockerAuth()).header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(5)).POST(HttpRequest.BodyPublishers.ofString("""
                        {"modelName":"synthetic-model-revision","matchPattern":"^synthetic-model-revision$",
                        "unit":"TOKENS","pricingTiers":[{"name":"Synthetic test prices","isDefault":true,
                        "priority":0,"conditions":[],"prices":{"input":0.000002,"output":0.000008,
                        "input_cached_tokens":0.000001,"output_reasoning_tokens":0.000004}}]}
                        """)).build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("create disposable pricing: %s", response.body()).isIn(200, 201);
    }

    private static boolean responseHasUnmaskedStructuredContent(JsonNode observations) {
        String payload = observations.toString();
        return payload.contains("fixture-first-turn") || payload.contains("fixture-reply");
    }

    private static Proof run(boolean nativeMode, boolean realLangfuse) throws IOException {
        return run(nativeMode, realLangfuse, null);
    }

    // null keeps the original 8-token privacy fixture; true/false selects tool loop behavior in the rich fixture.
    private static Proof run(boolean nativeMode, boolean realLangfuse, Boolean isolatedUsage) throws IOException {
        return run(nativeMode, realLangfuse, isolatedUsage, null);
    }

    private static Proof run(boolean nativeMode, boolean realLangfuse, Boolean isolatedUsage, String redaction)
            throws IOException {
        var requests = new ConcurrentLinkedQueue<String>();
        var wire = new ConcurrentLinkedQueue<ExportTraceServiceRequest>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            requests.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] bytes = """
                    {"id":"unsafe-response-id@example.invalid","object":"chat.completion","created":1,
                    "model":"synthetic-model-revision","choices":[{"index":0,
                    "message":{"role":"assistant","content":"fixture-reply"},"finish_reason":"stop"}],
                    "usage":%s}
                    """.formatted(isolatedUsage == null ? """
                    {"prompt_tokens":5,"completion_tokens":3,"total_tokens":8}""" : """
                    {"prompt_tokens":1000,"completion_tokens":500,"total_tokens":1500,
                    "prompt_tokens_details":{"cached_tokens":400},"completion_tokens_details":{"reasoning_tokens":200}}
                    """).getBytes(StandardCharsets.UTF_8);
            if ("omit-usage".equals(redaction)) {
                var without = (com.fasterxml.jackson.databind.node.ObjectNode) JSON.readTree(bytes);
                without.remove("usage");
                bytes = JSON.writeValueAsBytes(without);
            }
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (var out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.createContext("/otel-proof", exchange -> {
            wire.add(ExportTraceServiceRequest.parseFrom(exchange.getRequestBody()));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        String endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
        var exporter = InMemorySpanExporter.create();
        var sdk = SdkTracerProvider.builder();
        if (realLangfuse) {
            sdk.addSpanProcessor(BatchSpanProcessor.builder(OtlpHttpSpanExporter.builder()
                    .setEndpoint(dockerHost() + "/api/public/otel/v1/traces")
                    .addHeader("Authorization", dockerAuth())
                    .addHeader("x-langfuse-ingestion-version", "4").build()).build());
        }
        sdk.addSpanProcessor(BatchSpanProcessor.builder(OtlpHttpSpanExporter.builder()
                .setEndpoint(endpoint + "/otel-proof").build()).build());
        sdk.addSpanProcessor(SimpleSpanProcessor.create(exporter));
        try (var provider = sdk.build()) {
            OpenTelemetry otel = OpenTelemetrySdk.builder().setTracerProvider(provider).build();
            var tracer = new OtelTracer(otel.getTracer("micrometer"), new OtelCurrentTraceContext(), event -> {});
            var registry = ObservationRegistry.create();
            var model = OpenAiChatModel.builder()
                    .openAiApi(OpenAiApi.builder().baseUrl(endpoint).apiKey("synthetic-key").build())
                    .defaultOptions(OpenAiChatOptions.builder().model(ALIAS).stop(List.of("private-stop-sequence"))
                            .internalToolExecutionEnabled(!Boolean.TRUE.equals(isolatedUsage)).build())
                    .observationRegistry(registry).build();
            var runner = new ApplicationContextRunner()
                    .withConfiguration(AutoConfigurations.of(ObservationAutoConfiguration.class,
                            MicrometerTracingAutoConfiguration.class))
                    .withBean(OpenTelemetry.class, () -> otel, bean -> bean.setDestroyMethodName(""))
                    .withBean(Tracer.class, () -> tracer)
                    .withBean(ObservationRegistry.class, () -> registry);
            if (nativeMode) {
                runner = runner.withConfiguration(AutoConfigurations.of(LangfuseOtelCoreAutoConfiguration.class,
                                SpringAiAutoConfiguration.class))
                        .withPropertyValues("langfuse.otel-mode=external", "langfuse.spring-ai.instrumentation=native");
            }
            if (redaction != null && !"omit-usage".equals(redaction) && !"explicit-identity".equals(redaction)) {
                runner = runner.withPropertyValues("langfuse.spring-ai.structured-content=true",
                                "langfuse.content.capture-input=true", "langfuse.content.capture-output=true")
                        .withBean(ContentRedactor.class, () -> (type, value) -> switch (redaction) {
                            case "throws" -> throw new IllegalStateException("synthetic redactor failure");
                            case "malformed" -> value.replace("fixture-", "masked-") + "!invalid-json";
                            default -> value.replace("fixture-", "masked-");
                        });
            }
            runner.run(context -> {
                assertThat(context).hasNotFailed();
                var memory = MessageWindowChatMemory.builder().build();
                var chat = clientBuilder(model, registry).defaultSystem("fixture-system")
                        .defaultAdvisors(MessageChatMemoryAdvisor.builder(memory).build()).build();
                try (var metadataScope = "explicit-identity".equals(redaction)
                        ? io.github.chomingi.langfuse.otel.LangfuseContext.makeCurrent(
                                io.github.chomingi.langfuse.otel.LangfuseTraceContext.builder()
                                        .sessionId("opaque-fixture-session").userId("opaque-fixture-user").build())
                        : io.opentelemetry.context.Scope.noop()) {
                    for (String user : List.of("fixture-first-turn", "fixture-second-turn")) {
                        var reply = chat.prompt().user(user).advisors(spec -> spec.param(ChatMemory.CONVERSATION_ID, MEMORY_ID))
                                .call().chatResponse();
                        assertThat(reply.getMetadata().getModel()).isEqualTo(REVISION);
                        assertThat(reply.getMetadata().getId()).isEqualTo("unsafe-response-id@example.invalid");
                        assertThat(reply.getResult().getOutput().getText()).isEqualTo("fixture-reply");
                    }
                }
                assertThat(memory.get(MEMORY_ID)).hasSize(4);
            });
            assertThat(requests).hasSize(2);
            for (String request : requests) {
                assertThat(JSON.readTree(request).path("model").asText()).isEqualTo(ALIAS);
            }
            assertThat(requests.stream().skip(1).findFirst().orElseThrow())
                    .contains("fixture-first-turn", "fixture-second-turn");
            assertThat(provider.forceFlush().join(10, TimeUnit.SECONDS).isSuccess()).isTrue();
            var spans = exporter.getFinishedSpanItems();
            var wireIds = wire.stream().flatMap(batch -> batch.getResourceSpansList().stream())
                    .flatMap(resource -> resource.getScopeSpansList().stream())
                    .flatMap(scope -> scope.getSpansList().stream())
                    .map(span -> HexFormat.of().formatHex(span.getSpanId().toByteArray())).toList();
            assertThat(wireIds).containsExactlyInAnyOrderElementsOf(spans.stream().map(SpanData::getSpanId).toList());
            assertThat(spans).filteredOn(span -> span.getName().startsWith("chat ")).hasSize(2)
                    .allSatisfy(span -> {
                        assertThat(value(span, "gen_ai.request.model")).isEqualTo(ALIAS);
                        assertThat(value(span, "gen_ai.response.model")).isEqualTo(REVISION);
                    });
            return new Proof(spans, wire.stream().map(Object::toString).collect(Collectors.joining("\n")));
        } finally {
            server.stop(0);
        }
    }

    private static String value(SpanData span, String key) {
        return span.getAttributes().get(AttributeKey.stringKey(key));
    }

    private record Proof(List<SpanData> spans, String wire) {}
}
