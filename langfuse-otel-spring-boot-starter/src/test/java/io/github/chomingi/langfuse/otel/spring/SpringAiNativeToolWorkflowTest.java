package io.github.chomingi.langfuse.otel.spring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.contextpropagation.ObservationThreadLocalAccessor;
import io.github.chomingi.langfuse.otel.ContentRedactor;
import io.github.chomingi.langfuse.otel.ExceptionRedactor;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.otel.bridge.OtelCurrentTraceContext;
import io.micrometer.tracing.otel.bridge.OtelTracer;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceRequest;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.ai.tool.function.FunctionToolCallback;
import org.springframework.boot.actuate.autoconfigure.observation.ObservationAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.tracing.MicrometerTracingAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Base64;
import java.util.concurrent.TimeUnit;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class SpringAiNativeToolWorkflowTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String TOOL = "lookup_coupon";
    private static final String ID = "call_coupon_1";
    private static final String ARG = "private-fixture-coupon";
    private static final String RESULT = "private-fixture-eligible";
    private static final String TOOL_DESCRIPTION = "private-fixture-tool-description";
    private static final String TOOL_SCHEMA = "private-fixture-tool-schema";
    private static final String TYPE = "langfuse.observation.type";
    private static final String USAGE = "langfuse.observation.usage_details";

    private enum Variant { INTERNAL, SYNC, SSE, MULTI_TURN, PARALLEL, BATCH, RETURN_DIRECT, NO_ARGUMENTS, MULTIPLE_CHOICES, RECOVERED_FAILURE, CAPTURE, REDACTOR_FAILURE, DOCKER }

    record CouponRequest(String code) {}

    record Workflow(List<SpanData> spans, List<JsonNode> requests, int tools) {
        List<SpanData> spansOfType(String type) {
            return spans.stream().filter(span -> type.equals(attr(span, TYPE))).toList();
        }
    }

    @Test
    void officialInternalLoopReportsCumulativeUsageWithoutLoadingTheStarter() throws Exception {
        Workflow official = run(false, Variant.INTERNAL);
        var models = official.spans().stream().filter(span -> span.getName().startsWith("chat ")).toList();
        assertThat(official.requests()).hasSize(2);
        assertThat(official.tools()).isOne();
        assertThat(models).extracting(s -> attr(s, "gen_ai.usage.input_tokens")).containsExactly("5", "16");
        assertThat(models).extracting(s -> attr(s, "gen_ai.usage.output_tokens")).containsExactly("3", "10");
        assertThat(models).allSatisfy(s -> assertThat(attr(s, TYPE)).isNull());
        var report = JSON.createObjectNode().put("providerCalls", 2).put("toolExecutions", 1);
        var rounds = report.putArray("rounds");
        for (int i = 0; i < models.size(); i++) {
            var span = models.get(i);
            rounds.addObject().put("id", span.getSpanId()).put("traceId", span.getTraceId())
                    .put("parentId", span.getParentSpanId())
                    .put("providerInput", i == 0 ? 5 : 11).put("providerOutput", i == 0 ? 3 : 7)
                    .put("observationInput", Integer.parseInt(attr(span, "gen_ai.usage.input_tokens")))
                    .put("observationOutput", Integer.parseInt(attr(span, "gen_ai.usage.output_tokens")));
        }
        System.out.println("P1_UPSTREAM_USAGE_EVIDENCE " + JSON.writeValueAsString(report));
    }

    @Test
    void nativeSpringAiObservesSeparateRoundsAndToolWithoutDuplicatingSpans() throws Exception {
        Workflow official = run(false, Variant.INTERNAL);
        Workflow starter = run(true, Variant.INTERNAL);
        for (Workflow workflow : List.of(official, starter)) {
            assertThat(workflow.requests()).hasSize(2);
            assertThat(workflow.tools()).isOne();
            assertThat(workflow.requests().get(1).path("messages").findValuesAsText("tool_call_id"))
                    .containsExactly(ID);
            assertThat(workflow.requests().get(1).path("messages").findValuesAsText("content"))
                    .anyMatch(content -> content.contains(RESULT));
            assertThat(workflow.spans()).hasSize(4);
            SpanData root = workflow.spans().stream().filter(s -> s.getName().equals("coupon-workflow"))
                    .findFirst().orElseThrow();
            assertThat(workflow.spans()).filteredOn(s -> s != root).allSatisfy(s -> {
                assertThat(s.getTraceId()).isEqualTo(root.getTraceId());
                assertThat(s.getParentSpanId()).isEqualTo(root.getSpanId());
            });
            System.out.println("TOOL_BASELINE " + workflow.spans().stream()
                    .map(s -> s.getName() + ":" + attr(s, TYPE) + ":" + attr(s, USAGE)).toList());
        }
        assertThat(starter.spansOfType("generation")).extracting(s -> attr(s, USAGE))
                .containsExactly("{\"input\":5,\"output\":3,\"total\":8}",
                        "{\"input\":16,\"output\":10,\"total\":26}");
        assertThat(starter.spansOfType("tool")).hasSize(1);
    }

    @ParameterizedTest
    @EnumSource(value = Variant.class, names = {"INTERNAL", "SYNC", "SSE"})
    void providerValidationPreservesToolCallsAndReportsOnlyEachRoundsUsage(Variant variant) throws Exception {
        Workflow workflow = run(true, variant, true);
        assertThat(workflow.requests()).hasSize(2).allSatisfy(request ->
                assertThat(request.path("stream").asBoolean()).isEqualTo(variant == Variant.SSE));
        assertThat(workflow.requests().get(1).path("messages").findValuesAsText("tool_call_id")).containsExactly(ID);
        assertThat(workflow.requests().get(1).path("messages").findValuesAsText("content"))
                .anyMatch(content -> content.contains(RESULT));
        assertThat(workflow.tools()).isOne();
        assertThat(workflow.spans()).hasSize(4);
        assertThat(workflow.spansOfType("tool")).singleElement().satisfies(tool -> {
            if (variant != Variant.INTERNAL) {
                assertThat(attr(tool, "gen_ai.tool.call.id")).isEqualTo(ID);
            }
            assertThat(attr(tool, "spring_ai.langfuse.usage.validation")).isNull();
        });

        var rounds = workflow.spansOfType("generation");
        assertThat(rounds).hasSize(2);
        assertThat(rounds.get(0).getAttributes().get(
                AttributeKey.stringArrayKey("spring_ai.langfuse.tool.request.ids"))).containsExactly(ID);
        assertThat(rounds.get(1).getAttributes().get(
                AttributeKey.stringArrayKey("spring_ai.langfuse.tool.response.ids"))).containsExactly(ID);
        // Check both consumers. An OTel reader and a Langfuse reader must each see 8 + 18, never 8 + 26.
        assertThat(rounds).extracting(s -> attr(s, "gen_ai.usage.input_tokens")).containsExactly("5", "11");
        assertThat(rounds).extracting(s -> attr(s, "gen_ai.usage.output_tokens")).containsExactly("3", "7");
        assertThat(rounds).extracting(s -> attr(s, "gen_ai.usage.total_tokens")).containsExactly("8", "18");
        assertThat(rounds).extracting(s -> attr(s, USAGE))
                .containsExactly("{\"input\":5,\"output\":3,\"total\":8}",
                        "{\"input\":11,\"output\":7,\"total\":18}");
        assertThat(rounds).extracting(s -> attr(s, "spring_ai.langfuse.usage.validation"))
                .containsExactly("matched", variant == Variant.INTERNAL ? "mismatch" : "matched");
        assertThat(rounds).extracting(s -> s.getAttributes().get(
                AttributeKey.longKey("spring_ai.langfuse.usage.provider_total_tokens"))).containsExactly(8L, 18L);
        assertThat(rounds).extracting(s -> s.getAttributes().get(
                AttributeKey.longKey("spring_ai.langfuse.usage.observed_total_tokens")))
                .containsExactly(8L, variant == Variant.INTERNAL ? 26L : 18L);
        assertThat(rounds).extracting(s -> s.getAttributes().get(
                AttributeKey.longKey("spring_ai.langfuse.provider.attempts"))).containsExactly(1L, 1L);
    }

    @Test
    void correlationAndUsageDescribeActualProviderTurns() throws Exception {
        Workflow workflow = run(true, Variant.SYNC);
        assertThat(workflow.spansOfType("generation")).hasSize(2);
        assertThat(workflow.spansOfType("generation")).extracting(s -> attr(s, USAGE))
                .containsExactly("{\"input\":5,\"output\":3,\"total\":8}",
                        "{\"input\":11,\"output\":7,\"total\":18}");
        assertThat(workflow.spansOfType("generation").get(0).getAttributes().get(
                AttributeKey.stringArrayKey("spring_ai.langfuse.tool.request.ids"))).containsExactly(ID);
        assertThat(workflow.spansOfType("generation").get(1).getAttributes().get(
                AttributeKey.stringArrayKey("spring_ai.langfuse.tool.response.ids"))).containsExactly(ID);
        assertThat(workflow.spansOfType("tool"))
                .singleElement().satisfies(s -> assertThat(attr(s, "gen_ai.tool.call.id")).isEqualTo(ID));
    }

    @Test
    void correlationWorksThroughTheActualSseToolWorkflow() throws Exception {
        Workflow workflow = run(true, Variant.SSE);
        assertThat(workflow.requests()).hasSize(2).allSatisfy(request -> assertThat(request.path("stream").asBoolean()).isTrue());
        assertThat(workflow.spansOfType("generation")).extracting(s -> attr(s, USAGE))
                .containsExactly("{\"input\":5,\"output\":3,\"total\":8}",
                        "{\"input\":11,\"output\":7,\"total\":18}");
        assertThat(workflow.spansOfType("tool")).singleElement()
                .satisfies(s -> assertThat(attr(s, "gen_ai.tool.call.id")).isEqualTo(ID));
        assertThat(workflow.tools()).isOne();
        var gens = workflow.spansOfType("generation");
        var first = JSON.readTree(attr(gens.get(0), "langfuse.observation.output"));
        assertThat(first.findValuesAsText("id")).containsExactly(ID);
        assertThat(first.findValuesAsText("arguments")).containsExactly("{\"code\":\"[masked]-coupon\"}");
        var next = JSON.readTree(attr(gens.get(1), "langfuse.observation.input"));
        assertThat(next.findValuesAsText("id")).containsExactly(ID, ID);
        assertThat(next.findValuesAsText("result")).singleElement().asString().contains("[masked]-eligible");
    }

    @Test
    void nativeManagerCorrelatesAnEmptyArgumentAndASecondProviderChoice() throws Exception {
        for (Variant variant : List.of(Variant.NO_ARGUMENTS, Variant.MULTIPLE_CHOICES)) {
            Workflow workflow = run(true, variant);
            assertThat(workflow.spansOfType("tool")).singleElement()
                    .satisfies(s -> assertThat(attr(s, "gen_ai.tool.call.id")).isEqualTo(ID));
            assertThat(workflow.requests()).hasSize(2);
            assertThat(workflow.tools()).isOne();
        }
    }

    @Test
    void aSecondToolRoundKeepsItsOwnIdAndDoesNotRecountPreviousUsage() throws Exception {
        Workflow workflow = run(true, Variant.MULTI_TURN);
        assertThat(workflow.requests()).hasSize(3);
        assertThat(workflow.spansOfType("tool")).extracting(s -> attr(s, "gen_ai.tool.call.id"))
                .containsExactly(ID, "call_coupon_2");
        assertThat(workflow.spansOfType("generation")).extracting(s -> attr(s, USAGE)).containsExactly(
                "{\"input\":5,\"output\":3,\"total\":8}", "{\"input\":5,\"output\":3,\"total\":8}",
                "{\"input\":11,\"output\":7,\"total\":18}");
    }

    @Test
    void applicationManagedParallelToolsWithIdenticalArgumentsKeepTheirOwnIdsAndParent() throws Exception {
        Workflow workflow = run(true, Variant.PARALLEL);
        assertThat(workflow.requests()).hasSize(2);
        assertThat(workflow.tools()).isEqualTo(2);
        assertThat(workflow.requests().get(1).path("messages").findValuesAsText("tool_call_id"))
                .containsExactly(ID, "call_coupon_2");
        SpanData root = workflow.spans().stream().filter(s -> s.getName().equals("coupon-workflow"))
                .findFirst().orElseThrow();
        assertThat(workflow.spansOfType("tool")).hasSize(2).allSatisfy(span -> {
            assertThat(span.getTraceId()).isEqualTo(root.getTraceId());
            assertThat(span.getParentSpanId()).isEqualTo(root.getSpanId());
        }).extracting(s -> attr(s, "gen_ai.tool.call.id")).containsExactlyInAnyOrder(ID, "call_coupon_2");
        assertThat(workflow.spansOfType("generation").get(1).getAttributes().get(
                AttributeKey.stringArrayKey("spring_ai.langfuse.tool.response.ids")))
                .containsExactly(ID, "call_coupon_2");
    }

    @Test
    void anUnpartitionedBatchKeepsProviderHistoryButDoesNotGuessEitherToolSpanId() throws Exception {
        Workflow workflow = run(true, Variant.BATCH);
        assertThat(workflow.requests()).hasSize(2);
        assertThat(workflow.tools()).isEqualTo(2);
        assertThat(workflow.spansOfType("tool")).hasSize(2)
                .allSatisfy(span -> assertThat(attr(span, "gen_ai.tool.call.id")).isNull());
        assertThat(workflow.requests().get(1).path("messages").findValuesAsText("tool_call_id"))
                .containsExactly(ID, "call_coupon_2");
    }

    @Test
    void returnDirectPreservesTheNativeResultAndDoesNotRequestAnotherGeneration() throws Exception {
        Workflow workflow = run(true, Variant.RETURN_DIRECT);
        assertThat(workflow.requests()).hasSize(1);
        assertThat(workflow.tools()).isOne();
        assertThat(workflow.spansOfType("generation")).hasSize(1);
        assertThat(workflow.spansOfType("tool")).singleElement()
                .satisfies(span -> assertThat(attr(span, "gen_ai.tool.call.id")).isEqualTo(ID));
    }

    @Test
    void toolCaptureIsOffByDefaultAndPoliciesApplyToFullWirePayload() throws Exception {
        for (Variant variant : List.of(Variant.SYNC, Variant.CAPTURE, Variant.REDACTOR_FAILURE)) {
            Workflow workflow = run(true, variant);
            assertThat(workflow.spansOfType("tool")).singleElement().satisfies(span -> {
                String input = attr(span, "langfuse.observation.input");
                String output = attr(span, "langfuse.observation.output");
                if (variant == Variant.CAPTURE) {
                    assertThat(input).contains("[masked]-coupon");
                    assertThat(output).contains("[masked]-eligible");
                } else {
                    assertThat(input).isNull();
                    assertThat(output).isNull();
                }
            });
            assertThat(workflow.tools()).isOne();
        }
    }

    @Test
    void recoveredToolFailureIsRecordedWithoutChangingWhatTheModelReceives() throws Exception {
        Workflow workflow = run(true, Variant.RECOVERED_FAILURE);
        assertThat(workflow.requests()).hasSize(2);
        assertThat(workflow.requests().get(1).path("messages").findValuesAsText("content"))
                .contains(RESULT);
        assertThat(workflow.spansOfType("tool")).singleElement().satisfies(span -> {
            assertThat(span.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
            assertThat(span.getEvents().toString()).contains("[masked exception]").doesNotContain("private-fixture");
            assertThat(attr(span, "langfuse.observation.output")).isNull();
        });
    }

    @Test
    @EnabledIfSystemProperty(named = "langfuse.tool.e2e", matches = "true")
    void toolWorkflowIsReadableOnRealLangfuse() throws Exception {
        run(true, Variant.DOCKER);
    }

    private static Workflow run(boolean nativeMode, Variant variant) throws Exception {
        return run(nativeMode, variant, false);
    }

    private static Workflow run(boolean nativeMode, Variant variant, boolean validateUsage) throws Exception {
        boolean internal = variant == Variant.INTERNAL;
        boolean capture = List.of(Variant.SSE, Variant.CAPTURE, Variant.RECOVERED_FAILURE, Variant.REDACTOR_FAILURE,
                Variant.DOCKER).contains(variant);
        boolean docker = variant == Variant.DOCKER;
        boolean wire = nativeMode && !internal;
        var wirePayloads = new ConcurrentLinkedQueue<byte[]>();
        var requests = new ConcurrentLinkedQueue<JsonNode>();
        var toolCalls = new AtomicInteger();
        var workersReady = new java.util.concurrent.CyclicBarrier(2);
        var exporter = InMemorySpanExporter.create();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            JsonNode request = JSON.readTree(exchange.getRequestBody());
            requests.add(request);
            long received = request.path("messages").findValuesAsText("role").stream().filter("tool"::equals).count();
            boolean finalRound = received >= (variant == Variant.MULTI_TURN ? 2 : 1);
            String reply = finalRound ? """
                    {"id":"response_final","object":"chat.completion","created":1,"model":"gpt-4o-mini",
                    "choices":[{"index":0,"message":{"role":"assistant","content":"eligible"},"finish_reason":"stop"}],
                    "usage":{"prompt_tokens":11,"completion_tokens":7,"total_tokens":18}}
                    """ : """
                    {"id":"response_tool","object":"chat.completion","created":1,"model":"gpt-4o-mini",
                    "choices":[{"index":0,"message":{"role":"assistant","tool_calls":[{"id":"%s","type":"function",
                    "function":{"name":"%s","arguments":"{\\"code\\":\\"%s\\"}"}}]},"finish_reason":"tool_calls"}],
                    "usage":{"prompt_tokens":5,"completion_tokens":3,"total_tokens":8}}
                    """.formatted(received == 0 ? ID : "call_coupon_2", TOOL, ARG);
            if (!finalRound && (variant == Variant.NO_ARGUMENTS || variant == Variant.MULTIPLE_CHOICES)) {
                var response = JSON.readTree(reply);
                var choices = (com.fasterxml.jackson.databind.node.ArrayNode) response.path("choices");
                if (variant == Variant.NO_ARGUMENTS) {
                    var function = (com.fasterxml.jackson.databind.node.ObjectNode) choices.get(0).path("message")
                            .path("tool_calls").get(0).path("function");
                    function.put("arguments", "");
                } else {
                    ((com.fasterxml.jackson.databind.node.ObjectNode) choices.get(0)).put("index", 1);
                    choices.insert(0, JSON.readTree("""
                            {"index":0,"message":{"role":"assistant","content":"alternate"},"finish_reason":"stop"}
                            """));
                }
                reply = response.toString();
            }
            if (!finalRound && (variant == Variant.PARALLEL || variant == Variant.BATCH)) {
                var response = JSON.readTree(reply);
                var calls = (com.fasterxml.jackson.databind.node.ArrayNode) response.path("choices").get(0)
                        .path("message").path("tool_calls");
                var second = (com.fasterxml.jackson.databind.node.ObjectNode) calls.get(0).deepCopy();
                calls.add(second.put("id", "call_coupon_2"));
                reply = response.toString();
            }
            boolean stream = request.path("stream").asBoolean();
            byte[] bytes = (stream ? asSse(reply) : reply).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", stream ? "text/event-stream" : "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (var output = exchange.getResponseBody()) {
                output.write(bytes);
            }
        });
        server.createContext("/otel-proof", exchange -> {
            wirePayloads.add(exchange.getRequestBody().readAllBytes());
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        String host = docker ? System.getenv("LANGFUSE_HOST") : null;
        String authorization = docker ? "Basic " + Base64.getEncoder().encodeToString(
                (System.getenv("LANGFUSE_PUBLIC_KEY") + ":" + System.getenv("LANGFUSE_SECRET_KEY"))
                        .getBytes(StandardCharsets.UTF_8)) : null;
        var builder = SdkTracerProvider.builder();
        if (wire) {
            builder.addSpanProcessor(BatchSpanProcessor.builder(OtlpHttpSpanExporter.builder()
                            .setEndpoint("http://127.0.0.1:" + server.getAddress().getPort() + "/otel-proof").build())
                    .setScheduleDelay(Duration.ofHours(1)).build());
        }
        if (docker) {
            assertThat(URI.create(host).getScheme()).isEqualTo("https");
            assertThat(URI.create(host).getHost()).isEqualTo("127.0.0.1");
            builder.addSpanProcessor(SimpleSpanProcessor.create(OtlpHttpSpanExporter.builder()
                    .setEndpoint(host + "/api/public/otel/v1/traces").addHeader("Authorization", authorization)
                    .addHeader("x-langfuse-ingestion-version", "4").build()));
        }
        try (SdkTracerProvider provider = builder.addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()) {
            OpenTelemetry otel = OpenTelemetrySdk.builder().setTracerProvider(provider).build();
            ObservationRegistry registry = ObservationRegistry.create();
            var tracer = new OtelTracer(otel.getTracer("micrometer"), new OtelCurrentTraceContext(), event -> {});
            var managerBuilder = ToolCallingManager.builder().observationRegistry(registry);
            if (variant == Variant.RECOVERED_FAILURE) {
                managerBuilder.toolExecutionExceptionProcessor(SpringAiToolObservability.observeHandledErrors(
                        registry, failure -> RESULT));
            }
            ToolCallingManager manager = managerBuilder.build();
            var callback = FunctionToolCallback.builder(TOOL, (CouponRequest request) -> {
                assertThat(request.code()).isEqualTo(variant == Variant.NO_ARGUMENTS ? null : ARG);
                toolCalls.incrementAndGet();
                if (variant == Variant.PARALLEL) {
                    try {
                        workersReady.await(5, TimeUnit.SECONDS);
                    } catch (Exception failure) {
                        throw new AssertionError("The two tool executions did not overlap", failure);
                    }
                }
                if (wire) {
                    var context = registry.getCurrentObservation().getContext();
                    // A native attribute contributed by another convention cannot bypass our capture policy.
                    context.addHighCardinalityKeyValue(io.micrometer.common.KeyValue.of(
                            "spring.ai.tool.call.arguments", ARG));
                    context.addLowCardinalityKeyValue(io.micrometer.common.KeyValue.of(
                            "gen_ai.tool.call.result", RESULT));
                    context.addHighCardinalityKeyValue(io.micrometer.common.KeyValue.of(
                            "spring.ai.tool.definition.description", TOOL_DESCRIPTION));
                    context.addLowCardinalityKeyValue(io.micrometer.common.KeyValue.of(
                            "spring.ai.tool.definition.schema", TOOL_SCHEMA));
                }
                if (variant == Variant.RECOVERED_FAILURE) {
                    throw new IllegalArgumentException("private-fixture-error");
                }
                return RESULT;
            }).inputType(CouponRequest.class).description(TOOL_DESCRIPTION)
                    .inputSchema("""
                            {"type":"object","properties":{"code":{"type":"string","description":"%s"}}}
                            """.formatted(TOOL_SCHEMA))
                    .toolMetadata(org.springframework.ai.tool.metadata.ToolMetadata.builder()
                            .returnDirect(variant == Variant.RETURN_DIRECT).build()).build();
            var api = OpenAiApi.builder().baseUrl("http://127.0.0.1:" + server.getAddress().getPort())
                    .apiKey("fixture-key").build();
            var model = OpenAiChatModel.builder()
                    .openAiApi(validateUsage ? SpringAiOpenAiObservability.instrument(api, registry) : api)
                    .observationRegistry(registry).toolCallingManager(manager)
                    .defaultOptions(OpenAiChatOptions.builder().model("gpt-4o-mini")
                            .internalToolExecutionEnabled(internal).streamUsage(true).toolCallbacks(callback).build()).build();
            var runner = new ApplicationContextRunner()
                    .withConfiguration(AutoConfigurations.of(ObservationAutoConfiguration.class,
                            MicrometerTracingAutoConfiguration.class))
                    .withBean(OpenTelemetry.class, () -> otel, bean -> bean.setDestroyMethodName(""))
                    .withBean(Tracer.class, () -> tracer)
                    .withBean(ObservationRegistry.class, () -> registry);
            if (nativeMode) {
                runner = runner.withConfiguration(AutoConfigurations.of(LangfuseOtelCoreAutoConfiguration.class,
                            SpringAiAutoConfiguration.class))
                        .withPropertyValues("langfuse.otel-mode=external",
                                "langfuse.spring-ai.instrumentation=native", "langfuse.spring-ai.structured-content=" + (variant == Variant.SSE));
            }
            if (validateUsage) {
                runner = runner.withPropertyValues("langfuse.spring-ai.usage-validation=true");
            }
            if (capture) {
                runner = runner.withPropertyValues("langfuse.content.capture-input=true",
                                "langfuse.content.capture-output=true", "langfuse.exception.capture-message=true",
                                "langfuse.exception.capture-stack-trace=true")
                        .withBean(ContentRedactor.class, () -> (type, value) -> {
                            if (variant == Variant.REDACTOR_FAILURE) {
                                throw new IllegalStateException("fixture redactor failed");
                            }
                            return value.replace("private-fixture", "[masked]");
                        })
                        .withBean(ExceptionRedactor.class, () -> (type, value) -> "[masked exception]");
            }
            runner.run(context -> {
                assertThat(context).hasNotFailed();
                Observation.createNotStarted("coupon-workflow", registry).observe(() -> {
                    var prompt = new Prompt("Can the synthetic coupon be used?", model.getDefaultOptions());
                    var response = call(model, prompt, registry, variant);
                    for (int rounds = 0; !internal && response.hasToolCalls(); rounds++) {
                        assertThat(rounds).isLessThan(3);
                        List<Message> next;
                        if (variant == Variant.PARALLEL) {
                            next = parallelHistory(registry, manager, prompt, response);
                        } else {
                            var execution = SpringAiToolObservability.executeToolCalls(registry, manager, prompt, response);
                            next = execution.conversationHistory();
                            if (execution.returnDirect()) {
                                assertThat(variant).isEqualTo(Variant.RETURN_DIRECT);
                                var direct = (ToolResponseMessage) next.get(next.size() - 1);
                                assertThat(direct.getResponses()).singleElement().satisfies(tool -> {
                                    assertThat(tool.id()).isEqualTo(ID);
                                    assertThat(tool.responseData()).contains(RESULT);
                                });
                                return;
                            }
                        }
                        prompt = new Prompt(next, model.getDefaultOptions());
                        response = call(model, prompt, registry, variant);
                    }
                    assertThat(response.getResult().getOutput().getText()).isEqualTo("eligible");
                    if (validateUsage && variant != Variant.SSE) {
                        // The caller still sees Spring AI's original usage, including the internal cumulative total.
                        var usage = response.getMetadata().getUsage();
                        assertThat(usage.getPromptTokens()).isEqualTo(internal ? 16 : 11);
                        assertThat(usage.getCompletionTokens()).isEqualTo(internal ? 10 : 7);
                        assertThat(usage.getTotalTokens()).isEqualTo(internal ? 26 : 18);
                    }
                });
            });
            if (variant == Variant.SSE) {
                org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(5))
                        .until(() -> exporter.getFinishedSpanItems().size() == 4);
            }
            assertThat(provider.forceFlush().join(10, TimeUnit.SECONDS).isSuccess()).isTrue();
            var result = new Workflow(exporter.getFinishedSpanItems(), List.copyOf(requests), toolCalls.get());
            if (wire) {
                String submittedTools = result.requests().get(0).path("tools").toString();
                assertThat(submittedTools).contains(TOOL_DESCRIPTION, TOOL_SCHEMA);
                int exported = 0;
                for (byte[] bytes : wirePayloads) {
                    var request = ExportTraceServiceRequest.parseFrom(bytes);
                    assertThat(request.toString()).doesNotContain("private-fixture", "fixture-key");
                    exported += request.getResourceSpansList().stream()
                            .flatMap(resource -> resource.getScopeSpansList().stream())
                            .mapToInt(scope -> scope.getSpansCount()).sum();
                }
                assertThat(exported).isEqualTo(result.spans().size()).isPositive();
            }
            if (docker) {
                verifyReadBack(host, authorization, result);
            }
            return result;
        } finally {
            server.stop(0);
        }
    }

    private static List<Message> parallelHistory(ObservationRegistry registry, ToolCallingManager manager,
                                                 Prompt prompt, ChatResponse response) {
        var root = registry.getCurrentObservation();
        var assistant = response.getResult().getOutput();
        var workers = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var pending = assistant.getToolCalls().stream().map(call -> workers.submit(() -> {
                // Project the actual provider result to one call per worker, preserving the exact provider ID.
                var single = new AssistantMessage(assistant.getText()) {
                    @Override public List<ToolCall> getToolCalls() { return List.of(call); }
                    @Override public boolean hasToolCalls() { return true; }
                };
                try (var ignored = root.openScope()) {
                    var projected = new ChatResponse(List.of(new Generation(single)), response.getMetadata());
                    var local = SpringAiToolObservability.executeToolCalls(registry, manager, prompt, projected)
                            .conversationHistory();
                    return (ToolResponseMessage) local.get(local.size() - 1);
                }
            })).toList();
            var results = new java.util.ArrayList<ToolResponseMessage>();
            for (var job : pending) {
                results.add(job.get(8, TimeUnit.SECONDS));
            }
            var history = new java.util.ArrayList<Message>(prompt.getInstructions());
            history.add(assistant);
            history.addAll(results);
            return history;
        } catch (Exception failure) {
            throw new AssertionError("Parallel tool workflow failed", failure);
        } finally {
            workers.shutdownNow();
        }
    }

    private static ChatResponse call(OpenAiChatModel model, Prompt prompt, ObservationRegistry registry, Variant variant) {
        if (variant != Variant.SSE) {
            return model.call(prompt);
        }
        // Propagate only the workflow Observation; the framework owns each native streaming span.
        var root = registry.getCurrentObservation();
        List<ChatResponse> responses = model.stream(prompt)
                .contextWrite(context -> context.put(ObservationThreadLocalAccessor.KEY, root))
                .collectList().block(Duration.ofSeconds(10));
        return responses.stream().filter(r -> r.hasToolCalls()
                        || r.getResults().stream().anyMatch(g -> "eligible".equals(g.getOutput().getText())))
                .findFirst().orElseThrow();
    }

    private static String asSse(String json) throws java.io.IOException {
        var response = (com.fasterxml.jackson.databind.node.ObjectNode) JSON.readTree(json);
        var choice = (com.fasterxml.jackson.databind.node.ObjectNode) response.path("choices").get(0);
        var message = (com.fasterxml.jackson.databind.node.ObjectNode) choice.remove("message");
        message.path("tool_calls").forEach(tool -> ((com.fasterxml.jackson.databind.node.ObjectNode) tool).put("index", 0));
        var finish = choice.remove("finish_reason");
        var usage = response.remove("usage");
        response.put("object", "chat.completion.chunk");
        choice.set("delta", message);
        choice.putNull("finish_reason");
        String extra = "";
        if (message.path("tool_calls").isArray() && !message.path("tool_calls").isEmpty()) {
            var tool = (com.fasterxml.jackson.databind.node.ObjectNode) message.path("tool_calls").get(0);
            var function = (com.fasterxml.jackson.databind.node.ObjectNode) tool.path("function");
            String raw = function.path("arguments").asText();
            int split = raw.length() / 2;
            function.put("arguments", raw.substring(0, split));
            String parentDelta = response.toString();
            var tail = JSON.createObjectNode();
            tail.putArray("tool_calls").addObject().put("index", 0)
                    .putObject("function").put("arguments", raw.substring(split));
            choice.set("delta", tail);
            extra = "data: " + parentDelta + "\n\n";
        }
        String first = response.toString();
        choice.set("delta", JSON.createObjectNode());
        choice.set("finish_reason", finish);
        response.set("usage", usage);
        return extra + "data: " + first + "\n\ndata: " + response + "\n\ndata: [DONE]\n\n";
    }

    private static void verifyReadBack(String host, String auth, Workflow workflow) throws Exception {
        SpanData root = workflow.spans().stream().filter(span -> span.getName().equals("coupon-workflow"))
                .findFirst().orElseThrow();
        var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        var query = HttpRequest.newBuilder(URI.create(host + "/api/public/v2/observations?traceId="
                        + root.getTraceId() + "&fields=core,basic,io,metadata,model,usage"))
                .header("Authorization", auth).timeout(Duration.ofSeconds(5)).build();
        for (int attempt = 0; attempt < 30; attempt++) {
            var response = client.send(query, HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(200);
            var rows = JSON.readTree(response.body()).path("data");
            if (rows.size() < workflow.spans().size()) {
                Thread.sleep(1000);
                continue;
            }
            assertThat(rows).hasSize(4);
            assertThat(response.body()).doesNotContain("private-fixture", "fixture-key");
            var proof = JSON.createObjectNode().put("case", "native-tool-sync")
                    .put("traceId", root.getTraceId()).put("rootObservationId", root.getSpanId())
                    .put("providerCalls", workflow.requests().size()).put("toolExecutions", workflow.tools());
            var observations = proof.putArray("observations");
            int input = 0;
            int output = 0;
            int generations = 0;
            int tools = 0;
            for (JsonNode row : rows) {
                String id = row.path("id").asText();
                String name = row.path("name").asText();
                String type = row.path("type").asText();
                String parent = row.path("parentObservationId").asText(null);
                var evidence = observations.addObject().put("id", id).put("name", name)
                        .put("type", type).put("parentId", parent);
                if (!id.equals(root.getSpanId())) {
                    assertThat(parent).isEqualTo(root.getSpanId());
                }
                if (type.equals("GENERATION")) {
                    generations++;
                    int in = row.path("usageDetails").path("input").asInt();
                    int out = row.path("usageDetails").path("output").asInt();
                    input += in;
                    output += out;
                    evidence.put("inputTokens", in).put("outputTokens", out);
                } else if (type.equals("TOOL")) {
                    tools++;
                    String observedCallId = row.path("metadata").path("attributes.gen_ai.tool.call.id").textValue();
                    assertThat(observedCallId).as("Tool Call ID persisted by Langfuse").isEqualTo(ID);
                    assertThat(row.path("input").asText()).contains("[masked]-coupon");
                    assertThat(row.path("output").asText()).contains("[masked]-eligible");
                    evidence.put("callId", ID).put("callIdField", "metadata.attributes.gen_ai.tool.call.id")
                            .put("contentMasked", true);
                }
            }
            assertThat(generations).isEqualTo(workflow.requests().size()).isEqualTo(2);
            assertThat(tools).isEqualTo(workflow.tools()).isOne();
            assertThat(input).isEqualTo(16);
            assertThat(output).isEqualTo(10);
            proof.put("generations", generations).put("inputTokens", input).put("outputTokens", output);
            System.out.println("P1_TOOL_EVIDENCE " + JSON.writeValueAsString(proof));
            return;
        }
        throw new AssertionError("Synthetic tool observations were not ingested");
    }

    private static String attr(SpanData span, String key) {
        return span.getAttributes().get(AttributeKey.stringKey(key));
    }
}
