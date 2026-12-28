package io.github.chomingi.langfuse.otel.spring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.contextpropagation.ObservationThreadLocalAccessor;
import reactor.core.publisher.Hooks;
import io.github.chomingi.langfuse.otel.ContentRedactor;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceRequest;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.otel.bridge.OtelCurrentTraceContext;
import io.micrometer.tracing.otel.bridge.OtelTracer;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.ReadableSpan;
import io.opentelemetry.sdk.trace.ReadWriteSpan;
import io.opentelemetry.sdk.trace.SpanProcessor;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.ai.rag.Query;
import org.springframework.ai.rag.advisor.RetrievalAugmentationAdvisor;
import org.springframework.ai.rag.retrieval.search.VectorStoreDocumentRetriever;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.observation.AdvisorObservationConvention;
import org.springframework.ai.chat.client.observation.ChatClientObservationConvention;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.client.advisor.vectorstore.QuestionAnswerAdvisor;
import org.springframework.ai.document.Document;
import org.springframework.ai.document.MetadataMode;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.tool.function.FunctionToolCallback;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.ai.retry.RetryUtils;
import org.springframework.ai.vectorstore.SimpleVectorStore;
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
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SpringAiNativeRagWorkflowTest {
    // ChatClient, two Advisor observations, VectorStore, Embedding and ChatModel.
    private static final int STREAM_SPAN_COUNT = 6;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String TRANSFORMED = "private-fixture-transformed-query";
    private static final String QUERY = "private-fixture-query";
    private static final String FILTER = "private-fixture-filter";
    private static final String DOC = "private-fixture-coupon-policy";
    private static final String DOC_ID = "private-fixture-document-id";
    private static final String DOC_METADATA = "private-fixture-document-metadata";
    private static final String ADVISOR_CONTEXT = "private-fixture-advisor-context";
    private static final String EMBEDDING_ERROR = "private-fixture-embedding-error";
    private static final String VECTOR_X = "0.31234565";
    private static final String VECTOR_Y = "0.8123455";
    private static final String MODEL_ERROR = "private-fixture-model-error";
    private static final AttributeKey<Long> COUNT = AttributeKey.longKey("spring_ai.langfuse.retrieval.result_count");
    private static final String TYPE = "langfuse.observation.type";

    private enum Mode { OFFICIAL, P1_1, DEFAULT, CAPTURE, REDACTOR_FAILS, EMPTY, EMBEDDING_FAILS,
        STORE_FAILS, GENERATION_FAILS, MULTIPLE, PARALLEL, STREAM, MODULAR, MODULAR_FAILS, TOOL, VALIDATED_TOOL;

        boolean toolLoop() {
            return this == TOOL || this == VALIDATED_TOOL;
        }
    }
    record CouponLookup(String code) {}

    record Proof(List<SpanData> spans, String wire) {}

    @Test
    void officialWorkflowProducesOneNativeSearchAndExposesQueryAndFilter() throws IOException {
        SpanData search = search(run(Mode.OFFICIAL).spans());
        assertThat(attr(search, TYPE)).isNull();
        assertThat(attr(search, "db.vector.query.content")).contains(QUERY);
        assertThat(attr(search, "db.vector.query.filter")).contains(FILTER);
    }

    @Test
    void nativeStarterReusesSearchSpanWithoutExportingRawQueryOrFilter() throws IOException {
        Proof proof = run(Mode.DEFAULT);
        SpanData search = search(proof.spans());
        assertThat(proof.wire()).contains("retriever").doesNotContain(QUERY, FILTER, DOC, DOC_ID,
                DOC_METADATA, ADVISOR_CONTEXT);
        assertThat(attr(search, "db.vector.query.content")).isNull();
        assertThat(attr(search, "db.vector.query.filter")).isNull();
        assertThat(attr(search, TYPE)).isEqualTo("retriever");
        assertThat(proof.spans()).filteredOn(s -> s.getName().startsWith("embedding "))
                .singleElement().satisfies(s -> assertThat(attr(s, TYPE)).isEqualTo("embedding"));
    }

    @Test
    void wholeOtlpPayloadUsesRedactorAndNeverCopiesFilterOrArbitraryMetadata() throws IOException {
        Proof proof = run(Mode.CAPTURE);
        SpanData search = search(proof.spans());
        assertThat(attr(search, "langfuse.observation.input")).contains("[masked]-query");
        assertCapturedDocuments(JSON.getNodeFactory().textNode(attr(search, "langfuse.observation.output")));
        assertThat(proof.wire()).doesNotContain(QUERY, FILTER, DOC, DOC_ID, DOC_METADATA, ADVISOR_CONTEXT);
    }

    @Test
    void redactorFailuresOmitContentWithoutChangingTheResult() throws IOException {
        Proof proof = run(Mode.REDACTOR_FAILS);
        SpanData search = search(proof.spans());
        assertThat(attr(search, "langfuse.observation.input")).isNull();
        assertThat(attr(search, "langfuse.observation.output")).isNull();
        assertThat(proof.wire()).doesNotContain(QUERY, FILTER, DOC, DOC_ID, DOC_METADATA, ADVISOR_CONTEXT);
    }

    @Test
    void emptySearchCountsZeroAndDoesNotBecomeAnError() throws IOException {
        SpanData search = search(run(Mode.EMPTY).spans());
        assertThat(search.getAttributes().get(AttributeKey.longKey("spring_ai.langfuse.retrieval.result_count")))
                .isZero();
        assertThat(search.getStatus().getStatusCode()).isNotEqualTo(io.opentelemetry.api.trace.StatusCode.ERROR);
    }

    @Test
    void embeddingFailureDoesNotLeakViaRetrieverAdvisorOrChatClient() throws IOException {
        Proof proof = run(Mode.EMBEDDING_FAILS);
        SpanData search = search(proof.spans());
        assertThat(search.getStatus().getStatusCode()).isEqualTo(io.opentelemetry.api.trace.StatusCode.ERROR);
        assertThat(search.getAttributes().get(AttributeKey.longKey("spring_ai.langfuse.retrieval.result_count")))
                .isNull();
        assertThat(proof.wire()).doesNotContain(EMBEDDING_ERROR, QUERY, FILTER, DOC, DOC_ID,
                DOC_METADATA, ADVISOR_CONTEXT);
    }

    @Test
    void searchKeepsTheNativeEmbeddingAndGenerationHierarchyInAStream() throws IOException {
        Proof proof = run(Mode.STREAM);
        assertThat(proof.spans()).hasSize(STREAM_SPAN_COUNT);
        assertThat(proof.spans()).filteredOn(span -> span.getName().startsWith("chat ")).hasSize(1);
        assertThat(search(proof.spans()).getAttributes().get(COUNT)).isOne();
        assertThat(proof.wire()).doesNotContain(QUERY, FILTER, DOC, DOC_ID, DOC_METADATA);
    }

    @Test
    void severalDocumentsAndParallelRepeatedSearchesAreNotCollapsed() throws IOException {
        assertThat(search(run(Mode.MULTIPLE).spans()).getAttributes().get(COUNT)).isEqualTo(2);
        Proof parallel = run(Mode.PARALLEL);
        var retrievals = searches(parallel.spans());
        assertThat(retrievals).hasSize(2).allSatisfy(span -> {
            assertThat(attr(span, TYPE)).isEqualTo("retriever");
            assertThat(span.getAttributes().get(COUNT)).isOne();
        });
        assertThat(retrievals).extracting(SpanData::getTraceId).doesNotHaveDuplicates();
        assertThat(parallel.wire()).doesNotContain(QUERY, FILTER, DOC, DOC_ID, DOC_METADATA);
    }

    @Test
    void failedSearchAndFailedGenerationRemainDistinct() throws IOException {
        Proof store = run(Mode.STORE_FAILS);
        assertThat(search(store.spans()).getStatus().getStatusCode())
                .isEqualTo(io.opentelemetry.api.trace.StatusCode.ERROR);
        Proof generation = run(Mode.GENERATION_FAILS);
        assertThat(search(generation.spans()).getAttributes().get(COUNT)).isOne();
        assertThat(generation.wire()).doesNotContain(MODEL_ERROR, QUERY, FILTER, DOC);
    }

    @Test
    void modularAdvisorSearchesTransformedQueryWithoutExportingItOrAddingAnotherRetriever() throws IOException {
        Proof proof = run(Mode.MODULAR);
        SpanData search = search(proof.spans());
        assertThat(attr(search, TYPE)).isEqualTo("retriever");
        assertThat(proof.spans()).filteredOn(s -> s.getName().startsWith("embedding "))
                .singleElement().satisfies(s -> assertThat(attr(s, TYPE)).isEqualTo("embedding"));
        assertThat(search.getAttributes().get(COUNT)).isOne();
        assertThat(proof.wire()).doesNotContain(QUERY, TRANSFORMED, DOC, DOC_ID, DOC_METADATA);
    }

    @Test
    void advisorFailureIsMaskedWithoutCreatingAnUnexecutedRetriever() throws IOException {
        Proof proof = run(Mode.MODULAR_FAILS);
        assertThat(searches(proof.spans())).isEmpty();
        assertThat(proof.wire()).doesNotContain(TRANSFORMED, QUERY);
    }

    @Test
    void toolCallsDoNotRepeatRetrievalOrChangeExistingGenerationBoundaries() throws IOException {
        Proof proof = run(Mode.TOOL);
        assertThat(search(proof.spans()).getAttributes().get(COUNT)).isOne();
        assertThat(proof.spans()).filteredOn(span -> "tool".equals(attr(span, TYPE))).hasSize(1);
        assertThat(proof.spans()).filteredOn(span -> span.getName().startsWith("chat "))
                .hasSize(2).allSatisfy(span -> assertThat(attr(span, TYPE)).isEqualTo("generation"))
                .extracting(span -> attr(span, "langfuse.observation.usage_details"))
                .containsExactlyInAnyOrder("{\"input\":5,\"output\":3,\"total\":8}",
                        "{\"input\":10,\"output\":6,\"total\":16}");
        assertThat(proof.wire()).doesNotContain(QUERY, DOC, "private-fixture-tool-argument");
    }

    @Test
    void validationSeparatesTwoEightTokenGenerationsFromThreeEmbeddingTokens() throws IOException {
        Proof proof = run(Mode.VALIDATED_TOOL);
        var chats = proof.spans().stream().filter(s -> s.getName().startsWith("chat ")).toList();
        assertThat(chats).hasSize(2).allSatisfy(s -> {
            assertThat(attr(s, "langfuse.observation.usage_details"))
                    .isEqualTo("{\"input\":5,\"output\":3,\"total\":8}");
            assertThat(attr(s, "gen_ai.usage.total_tokens")).isEqualTo("8");
        });
        assertThat(chats).extracting(s -> attr(s, "spring_ai.langfuse.usage.validation"))
                .containsExactlyInAnyOrder("matched", "mismatch");
        assertThat(proof.spans()).filteredOn(s -> "embedding".equals(attr(s, TYPE))).singleElement()
                .satisfies(s -> {
                    assertThat(attr(s, "gen_ai.usage.input_tokens")).isEqualTo("3");
                    assertThat(attr(s, "spring_ai.langfuse.usage.validation")).isNull();
                });
        assertThat(proof.spans()).filteredOn(s -> "tool".equals(attr(s, TYPE))).hasSize(1);
        assertThat(proof.wire()).contains("spring_ai.langfuse.usage.validation", "mismatch")
                .doesNotContain(QUERY, DOC, "private-fixture-tool-argument");
    }

    @Test
    @EnabledIfSystemProperty(named = "langfuse.rag.e2e", matches = "true")
    void ragWorkflowIsReadableOnRealLangfuse() throws Exception {
        for (Mode mode : List.of(Mode.OFFICIAL, Mode.P1_1, Mode.DEFAULT, Mode.CAPTURE, Mode.REDACTOR_FAILS, Mode.EMPTY,
                Mode.EMBEDDING_FAILS, Mode.TOOL, Mode.VALIDATED_TOOL)) {
            assertLangfuseReadBack(mode, run(mode, true));
        }
    }

    private static void assertLangfuseReadBack(Mode mode, Proof proof) throws Exception {
        SpanData retrieval = search(proof.spans());
        var query = HttpRequest.newBuilder(URI.create(dockerHost() + "/api/public/v2/observations?traceId="
                        + retrieval.getTraceId() + "&fields=core,basic,io,metadata,model,usage"
                        + "&expandMetadata=attributes.db.operation.name,attributes.spring_ai.langfuse.retrieval.result_count"))
                .header("Authorization", dockerAuth()).timeout(Duration.ofSeconds(5)).build();
        var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        for (int attempt = 0; attempt < 30; attempt++) {
            var response = client.send(query, HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(200);
            JsonNode rows = JSON.readTree(response.body()).path("data");
            if (rows.size() < proof.spans().size()) {
                TimeUnit.SECONDS.sleep(1);
                continue;
            }
            boolean baseline = mode == Mode.OFFICIAL || mode == Mode.P1_1;
            if (baseline) {
                assertThat(response.body()).contains(QUERY, FILTER);
            } else {
                assertThat(response.body()).doesNotContain(QUERY, FILTER, DOC, DOC_ID, DOC_METADATA,
                        ADVISOR_CONTEXT, EMBEDDING_ERROR, "private-fixture-tool-argument", "0.312345", "0.812345");
            }
            assertThat(rows).hasSize(proof.spans().size());
            var retrievers = new java.util.ArrayList<JsonNode>();
            var byId = new java.util.HashMap<String, JsonNode>();
            var evidence = JSON.createObjectNode().put("case", mode.name())
                    .put("traceId", retrieval.getTraceId());
            var topology = evidence.putArray("observations");
            int queries = 0;
            int tools = 0;
            var generationUsage = new java.util.ArrayList<String>();
            SpanData embedding = proof.spans().stream()
                    .filter(span -> span.getName().startsWith("embedding ")).findFirst().orElseThrow();
            for (JsonNode row : rows) {
                String id = row.path("id").asText();
                String type = row.path("type").asText();
                assertThat(byId.put(id, row)).isNull();
                if ("RETRIEVER".equals(type)) {
                    retrievers.add(row);
                }
                if ("query".equals(row.path("metadata").path("attributes.db.operation.name").asText())) {
                    queries++;
                }
                if ("TOOL".equals(type)) {
                    tools++;
                }
                var entry = topology.addObject().put("id", id).put("type", type)
                        .put("name", row.path("name").asText())
                        .put("parentId", row.path("parentObservationId").asText(null))
                        .put("level", row.path("level").asText());
                if ("GENERATION".equals(type) || "EMBEDDING".equals(type)) {
                    JsonNode usage = row.path("usageDetails");
                    entry.set("usage", usage);
                    if (!embedding.getSpanId().equals(id)) {
                        generationUsage.add(usage.path("input").asText() + ":" + usage.path("output").asText());
                    }
                }
            }
            assertThat(queries).isOne();
            assertThat(tools).isEqualTo(mode.toolLoop() ? 1 : 0);
            if (mode.toolLoop()) {
                boolean validated = mode == Mode.VALIDATED_TOOL;
                assertThat(generationUsage).containsExactlyInAnyOrder("5:3", validated ? "5:3" : "10:6");
                evidence.put("providerGenerationTokens", 16).put("reportedGenerationTokens", validated ? 16 : 24);
            } else if (mode == Mode.EMBEDDING_FAILS) {
                assertThat(generationUsage).isEmpty();
            } else {
                assertThat(generationUsage).containsExactly("5:3");
            }
            for (SpanData expected : proof.spans()) {
                JsonNode row = byId.get(expected.getSpanId());
                assertThat(row).isNotNull();
                assertThat(row.path("parentObservationId").asText(null))
                        .isEqualTo(expected.getParentSpanContext().isValid() ? expected.getParentSpanId() : null);
            }
            if (mode != Mode.EMBEDDING_FAILS) {
                JsonNode embedded = byId.get(embedding.getSpanId());
                assertThat(embedded.path("type").asText()).isEqualTo(mode == Mode.OFFICIAL ? "GENERATION" : "EMBEDDING");
                assertThat(embedded.path("usageDetails").path("input").asInt(-1)).isEqualTo(3);
                evidence.put("embeddingTokens", 3);
            }
            if (baseline) {
                assertThat(retrievers).isEmpty();
                evidence.put("rawSearchAttributes", true);
                System.out.println("P1_RAG_EVIDENCE " + JSON.writeValueAsString(evidence));
                return;
            }
            assertThat(retrievers).hasSize(1);
            {
                JsonNode row = retrievers.get(0);
                assertThat(row.path("id").asText()).isEqualTo(retrieval.getSpanId());
                assertThat(row.path("parentObservationId").asText()).isEqualTo(retrieval.getParentSpanId());
                JsonNode count = row.path("metadata").path("attributes.spring_ai.langfuse.retrieval.result_count");
                if (mode == Mode.EMBEDDING_FAILS) {
                    assertThat(count.isMissingNode()).isTrue();
                    assertThat(row.path("level").asText()).isEqualTo("ERROR");
                    assertThat(row.path("statusMessage").asText()).doesNotContain(EMBEDDING_ERROR);
                } else {
                    assertThat(count.asText()).isEqualTo(mode == Mode.EMPTY ? "0" : "1");
                    assertThat(row.path("level").asText()).isNotEqualTo("ERROR");
                }
                if (mode == Mode.CAPTURE) {
                    assertThat(row.path("input").asText()).contains("[masked]-query");
                    JsonNode output = row.path("output");
                    assertCapturedDocuments(output);
                } else {
                    assertThat(row.path("input").asText("")).isEmpty();
                    assertThat(row.path("output").asText("")).isEmpty();
                }
                evidence.put("retrievalId", retrieval.getSpanId())
                        .put("resultCount", count.asText(null)).put("masked", mode == Mode.CAPTURE);
            }
            System.out.println("P1_RAG_EVIDENCE " + JSON.writeValueAsString(evidence));
            return;
        }
        throw new AssertionError("Synthetic RAG observations were not ingested");
    }

    private static void assertCapturedDocuments(JsonNode documents) {
        if (documents.isTextual()) {
            String text = documents.asText();
            String prefix = "[{id=[masked]-document-id, text=[masked]-coupon-policy, score=";
            String suffix = "}]";
            assertThat(text).startsWith(prefix).endsWith(suffix);
            double score = Double.parseDouble(text.substring(prefix.length(), text.length() - suffix.length()));
            assertThat(score).isCloseTo(1.0, org.assertj.core.data.Offset.offset(0.0001));
            return;
        }
        assertThat(documents.isArray()).isTrue();
        assertThat(documents).hasSize(1);
        JsonNode document = documents.get(0);
        assertThat(document.properties()).hasSize(3);
        assertThat(document.path("id").asText()).isEqualTo("[masked]-document-id");
        assertThat(document.path("text").asText()).isEqualTo("[masked]-coupon-policy");
        assertThat(document.path("score").isNumber()).isTrue();
        assertThat(document.path("score").asDouble()).isCloseTo(1.0, org.assertj.core.data.Offset.offset(0.0001));
    }

    static String dockerHost() {
        String host = System.getenv("LANGFUSE_HOST");
        assertThat(host).isNotNull();
        assertThat(URI.create(host).getScheme()).isEqualTo("https");
        assertThat(URI.create(host).getHost()).isEqualTo("127.0.0.1");
        return host;
    }

    static String dockerAuth() {
        return "Basic " + Base64.getEncoder().encodeToString(
                (System.getenv("LANGFUSE_PUBLIC_KEY") + ":" + System.getenv("LANGFUSE_SECRET_KEY"))
                        .getBytes(StandardCharsets.UTF_8));
    }

    private static String attr(SpanData span, String name) {
        return span.getAttributes().get(AttributeKey.stringKey(name));
    }

    private static SpanData search(List<SpanData> spans) {
        var queries = searches(spans);
        assertThat(queries).hasSize(1);
        return queries.get(0);
    }

    private static List<SpanData> searches(List<SpanData> spans) {
        return spans.stream().filter(span -> "query".equals(attr(span, "db.operation.name"))).toList();
    }

    private static Proof run(Mode mode) throws IOException {
        return run(mode, false);
    }

    private static Proof run(Mode mode, boolean realLangfuse) throws IOException {
        boolean nativeMode = mode != Mode.OFFICIAL;
        var wire = new ConcurrentLinkedQueue<ExportTraceServiceRequest>();
        var embeddings = new AtomicInteger();
        var modelRequests = new AtomicInteger();
        var toolCalls = new AtomicInteger();
        var modelInput = new AtomicReference<String>();
        var embeddingInput = new AtomicReference<String>();
        var seeded = new AtomicBoolean();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var serverWorkers = Executors.newFixedThreadPool(2);
        var simultaneousSearches = new CyclicBarrier(2);
        server.setExecutor(serverWorkers);
        server.createContext("/v1/embeddings", request -> {
            embeddingInput.set(new String(request.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            if (embeddings.incrementAndGet() > 0 && mode == Mode.EMBEDDING_FAILS && seeded.get()) {
                reply(request, 400, "{\"error\":{\"message\":\"" + EMBEDDING_ERROR + "\"}}");
                return;
            }
            if (mode == Mode.PARALLEL && seeded.get()) {
                await(simultaneousSearches);
            }
            reply(request, """
                    {"object":"list","model":"text-embedding-3-small",
                    "data":[{"object":"embedding","index":0,"embedding":%s}],
                    "usage":{"prompt_tokens":3,"total_tokens":3}}"""
                    .formatted("[" + VECTOR_X + "," + VECTOR_Y
                                + (mode == Mode.STORE_FAILS && seeded.get() ? ",0.1]" : "]")));
        });
        server.createContext("/v1/chat/completions", request -> {
            modelRequests.incrementAndGet();
            modelInput.set(new String(request.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            if (mode.toolLoop() && modelRequests.get() == 1) {
                var call = JSON.createObjectNode().put("id", "fixture_call").put("type", "function");
                call.putObject("function").put("name", "lookup_coupon").put("arguments",
                        JSON.createObjectNode().put("code", "private-fixture-tool-argument").toString());
                var body = JSON.createObjectNode().put("id", "fixture-tool").put("object", "chat.completion")
                        .put("created", 1).put("model", "gpt-4o-mini");
                body.putArray("choices").addObject().put("index", 0).put("finish_reason", "tool_calls")
                        .putObject("message").put("role", "assistant").putArray("tool_calls").add(call);
                body.putObject("usage").put("prompt_tokens", 5).put("completion_tokens", 3).put("total_tokens", 8);
                reply(request, body.toString());
                return;
            }
            if (mode == Mode.GENERATION_FAILS) {
                reply(request, 400, "{\"error\":{\"message\":\"" + MODEL_ERROR + "\"}}");
                return;
            }
            if (mode == Mode.STREAM) {
                reply(request, 200, "text/event-stream", """
                        data: {"id":"fixture","object":"chat.completion.chunk","created":1,"model":"gpt-4o-mini","choices":[{"index":0,"delta":{"role":"assistant","content":"eligible"},"finish_reason":"stop"}]}

                        data: [DONE]

                        """);
                return;
            }
            reply(request, """
                    {"id":"fixture","object":"chat.completion","created":1,"model":"gpt-4o-mini",
                    "choices":[{"index":0,"message":{"role":"assistant","content":"eligible"},"finish_reason":"stop"}],
                    "usage":{"prompt_tokens":5,"completion_tokens":3,"total_tokens":8}}""");
        });
        server.createContext("/otel-proof", request -> {
            wire.add(ExportTraceServiceRequest.parseFrom(request.getRequestBody()));
            request.sendResponseHeaders(200, -1);
            request.close();
        });
        server.start();
        var exporter = InMemorySpanExporter.create();
        var sdk = SdkTracerProvider.builder();
        var streamCompletion = new StreamSpanCompletion();
        if (realLangfuse) {
            sdk.addSpanProcessor(BatchSpanProcessor.builder(OtlpHttpSpanExporter.builder()
                    .setEndpoint(dockerHost() + "/api/public/otel/v1/traces")
                    .addHeader("Authorization", dockerAuth())
                    .addHeader("x-langfuse-ingestion-version", "4").build()).build());
        }
        // Queue wire export before exposing completion to a waiter that may immediately call forceFlush().
        sdk.addSpanProcessor(BatchSpanProcessor.builder(OtlpHttpSpanExporter.builder()
                        .setEndpoint("http://127.0.0.1:" + server.getAddress().getPort() + "/otel-proof").build())
                .setScheduleDelay(Duration.ofHours(1)).build());
        sdk.addSpanProcessor(SimpleSpanProcessor.create(exporter));
        if (mode == Mode.STREAM) {
            sdk.addSpanProcessor(streamCompletion);
        }
        try (var provider = sdk.build()) {
            OpenTelemetry otel = OpenTelemetrySdk.builder().setTracerProvider(provider).build();
            var tracer = new OtelTracer(otel.getTracer("micrometer"), new OtelCurrentTraceContext(), event -> {});
            var registry = ObservationRegistry.create();
            var api = OpenAiApi.builder().baseUrl("http://127.0.0.1:" + server.getAddress().getPort())
                    .apiKey("fixture-key").build();
            var clientApi = mode == Mode.VALIDATED_TOOL ? SpringAiOpenAiObservability.instrument(api, registry) : api;
            var modelBuilder = OpenAiChatModel.builder().openAiApi(clientApi).observationRegistry(registry);
            if (mode.toolLoop()) {
                var tool = FunctionToolCallback.builder("lookup_coupon", (CouponLookup lookup) -> {
                    assertThat(lookup.code()).isEqualTo("private-fixture-tool-argument");
                    toolCalls.incrementAndGet();
                    return "eligible";
                }).inputType(CouponLookup.class).description("Synthetic coupon lookup").build();
                modelBuilder.toolCallingManager(ToolCallingManager.builder().observationRegistry(registry).build())
                        .defaultOptions(OpenAiChatOptions.builder().model("gpt-4o-mini")
                                .internalToolExecutionEnabled(true).toolCallbacks(tool).build());
            }
            var model = modelBuilder.build();
            var embedding = new OpenAiEmbeddingModel(api, MetadataMode.EMBED,
                    OpenAiEmbeddingOptions.builder().model("text-embedding-3-small").build(),
                    RetryUtils.DEFAULT_RETRY_TEMPLATE, registry);
            var store = SimpleVectorStore.builder(embedding).observationRegistry(registry).build();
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
                                "langfuse.spring-ai.instrumentation=native");
            }
            if (mode == Mode.VALIDATED_TOOL) {
                runner = runner.withPropertyValues("langfuse.spring-ai.usage-validation=true");
            }
            if (mode == Mode.P1_1) {
                // Compare the same effective handlers as the P1-1 baseline without changing production configuration.
                runner = runner.withInitializer(context -> context.addBeanFactoryPostProcessor(beanFactory -> {
                    var registryWithoutRag = (org.springframework.beans.factory.support.BeanDefinitionRegistry) beanFactory;
                    registryWithoutRag.removeBeanDefinition("langfuseSpringAiVectorObservationHandler");
                    registryWithoutRag.removeBeanDefinition("langfuseSpringAiRagBoundaryHandler");
                }));
            }
            if (mode == Mode.CAPTURE || mode == Mode.REDACTOR_FAILS) {
                runner = runner.withPropertyValues("langfuse.content.capture-input=true",
                                "langfuse.content.capture-output=true")
                        .withBean(ContentRedactor.class, () -> (type, value) -> {
                            if (mode == Mode.REDACTOR_FAILS) {
                                throw new IllegalStateException("fixture redactor failure");
                            }
                            return value.replace("private-fixture", "[masked]");
                        });
            }
            runner.run(context -> {
                assertThat(context).hasNotFailed();
                store.add(List.of(new Document(DOC_ID, DOC, Map.of(
                        "scope", mode == Mode.EMPTY ? "other" : FILTER, "private", DOC_METADATA))));
                if (mode == Mode.MULTIPLE) {
                    store.add(List.of(new Document("private-fixture-second-id", "second-policy",
                            Map.of("scope", FILTER))));
                }
                seeded.set(true);
                assertThat(provider.forceFlush().join(10, TimeUnit.SECONDS).isSuccess()).isTrue();
                wire.clear();
                assertThat(exporter.getFinishedSpanItems()).filteredOn(span -> "add".equals(attr(span,
                        "db.operation.name"))).isNotEmpty().allSatisfy(span -> assertThat(attr(span, TYPE)).isNull());
                exporter.reset();
                if (mode == Mode.STREAM) {
                    streamCompletion.arm();
                }
                embeddings.set(0);
                var builder = clientBuilder(model, registry);
                if (mode == Mode.MODULAR || mode == Mode.MODULAR_FAILS) {
                    builder.defaultAdvisors(RetrievalAugmentationAdvisor.builder()
                            .documentRetriever(VectorStoreDocumentRetriever.builder().vectorStore(store).build())
                            .queryTransformers(query -> {
                                if (mode == Mode.MODULAR_FAILS) {
                                    throw new IllegalStateException(TRANSFORMED);
                                }
                                return new Query(TRANSFORMED, query.history(), query.context());
                            })
                            .documentPostProcessors((query, documents) -> List.copyOf(documents))
                            .build());
                } else {
                    builder.defaultAdvisors(QuestionAnswerAdvisor.builder(store).build());
                }
                var client = builder.build();
                if (mode == Mode.MODULAR_FAILS) {
                    assertThatThrownBy(() -> request(client, QUERY).call().content())
                            .hasMessageContaining(TRANSFORMED);
                    assertThat(embeddings.get()).isZero();
                    assertThat(modelRequests.get()).isZero();
                    return;
                }
                if (mode == Mode.PARALLEL) {
                    var requests = Executors.newFixedThreadPool(2);
                    try {
                        var a = requests.submit(() -> request(client, QUERY + "-a").call().content());
                        var b = requests.submit(() -> request(client, QUERY + "-b").call().content());
                        assertThat(a.get(15, TimeUnit.SECONDS)).isEqualTo("eligible");
                        assertThat(b.get(15, TimeUnit.SECONDS)).isEqualTo("eligible");
                    } catch (Exception failure) {
                        throw new AssertionError("Parallel workflows did not complete", failure);
                    } finally {
                        requests.shutdownNow();
                    }
                    assertThat(embeddings.get()).isEqualTo(2);
                    assertThat(modelRequests.get()).isEqualTo(2);
                    return;
                }
                var prompt = request(client, QUERY);
                if (mode == Mode.EMBEDDING_FAILS) {
                    assertThatThrownBy(() -> prompt.call().content()).hasMessageContaining(EMBEDDING_ERROR);
                    assertThat(modelRequests.get()).isZero();
                } else if (mode == Mode.STORE_FAILS) {
                    assertThatThrownBy(() -> prompt.call().content()).isInstanceOf(IllegalArgumentException.class);
                    assertThat(modelRequests.get()).isZero();
                } else if (mode == Mode.GENERATION_FAILS) {
                    assertThatThrownBy(() -> prompt.call().content()).hasMessageContaining(MODEL_ERROR);
                    assertThat(modelRequests.get()).isOne();
                } else {
                    String answer = mode == Mode.STREAM
                            ? stream(prompt, registry, streamCompletion)
                            : prompt.call().content();
                    assertThat(answer).isEqualTo("eligible");
                    if (mode.toolLoop()) {
                        assertThat(modelRequests.get()).isEqualTo(2);
                        assertThat(toolCalls.get()).isOne();
                        assertThat(modelInput.get()).contains("fixture_call", "eligible");
                    } else {
                        assertThat(modelRequests.get()).isOne();
                    }
                    if (mode == Mode.EMPTY) {
                        assertThat(modelInput.get()).doesNotContain(DOC);
                    } else {
                        assertThat(modelInput.get()).contains(DOC);
                    }
                }
                assertThat(embeddings.get()).isOne();
                if (mode == Mode.MODULAR) {
                    assertThat(embeddingInput.get()).contains(TRANSFORMED).doesNotContain(QUERY);
                }
            });
            var spans = exporter.getFinishedSpanItems();
            var queries = searches(spans);
            assertThat(queries).hasSize(mode == Mode.PARALLEL ? 2 : mode == Mode.MODULAR_FAILS ? 0 : 1);
            for (SpanData retrieval : queries) {
                assertThat(spans).filteredOn(span -> span.getSpanId().equals(retrieval.getParentSpanId())).hasSize(1);
                assertThat(spans).filteredOn(span -> span.getParentSpanId().equals(retrieval.getSpanId()))
                        .singleElement().satisfies(span -> {
                            assertThat(span.getName()).startsWith("embedding ");
                            assertThat(span.getTraceId()).isEqualTo(retrieval.getTraceId());
                        });
            }
            if (queries.size() == 1) {
                assertThat(spans).allSatisfy(span -> assertThat(span.getTraceId()).isEqualTo(queries.get(0).getTraceId()));
            }
            assertThat(provider.forceFlush().join(10, TimeUnit.SECONDS).isSuccess()).isTrue();
            assertThat(wire).isNotEmpty();
            if (mode == Mode.STREAM) {
                var wireSpanIds = wire.stream().flatMap(batch -> batch.getResourceSpansList().stream())
                        .flatMap(resource -> resource.getScopeSpansList().stream())
                        .flatMap(scope -> scope.getSpansList().stream())
                        .map(span -> HexFormat.of().formatHex(span.getSpanId().toByteArray())).toList();
                assertThat(wireSpanIds).containsExactlyInAnyOrderElementsOf(spans.stream()
                        .map(SpanData::getSpanId).toList());
            }
            String payload = wire.stream().map(Object::toString).collect(java.util.stream.Collectors.joining("\n"));
            assertThat(payload).doesNotContain("0.312345", "0.812345");
            return new Proof(spans, payload);
        } finally {
            server.stop(0);
            serverWorkers.shutdownNow();
        }
    }

    // Match an app that explicitly enables Spring Boot's automatic Reactor context propagation.
    private static String stream(ChatClient.ChatClientRequestSpec request, ObservationRegistry registry,
                                 StreamSpanCompletion spanCompletion) {
        var accessor = ObservationThreadLocalAccessor.getInstance();
        var previous = accessor.getObservationRegistry();
        boolean propagationWasEnabled = Hooks.isAutomaticContextPropagationEnabled();
        accessor.setObservationRegistry(registry);
        if (!propagationWasEnabled) {
            Hooks.enableAutomaticContextPropagation();
        }
        try {
            var fragments = request.stream().content().collectList().block(Duration.ofSeconds(10));
            assertThat(fragments).isNotNull();
            // A Reactor terminal signal can release block() before Spring AI's upstream doFinally handlers.
            spanCompletion.await();
            return String.join("", fragments);
        } finally {
            if (!propagationWasEnabled) {
                Hooks.disableAutomaticContextPropagation();
            }
            accessor.setObservationRegistry(previous);
        }
    }

    private static final class StreamSpanCompletion implements SpanProcessor {
        private final CountDownLatch exported = new CountDownLatch(STREAM_SPAN_COUNT);
        private volatile boolean armed;

        void arm() {
            armed = true;
        }

        void await() {
            try {
                assertThat(exported.await(10, TimeUnit.SECONDS))
                        .as("all %s native workflow spans queued for OTLP and exported in memory; %s still missing",
                                STREAM_SPAN_COUNT, exported.getCount())
                        .isTrue();
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Interrupted awaiting streamed workflow spans", failure);
            }
        }

        @Override
        public void onStart(io.opentelemetry.context.Context parentContext, ReadWriteSpan span) {
            // This sentinel only tracks completion.
        }

        @Override
        public boolean isStartRequired() {
            return false;
        }

        @Override
        public void onEnd(ReadableSpan span) {
            if (armed) {
                exported.countDown();
            }
        }

        @Override
        public boolean isEndRequired() {
            return true;
        }
    }

    private static ChatClient.ChatClientRequestSpec request(ChatClient client, String query) {
        return client.prompt().user(query).advisors(spec -> spec
                .param(QuestionAnswerAdvisor.FILTER_EXPRESSION, "scope == '" + FILTER + "'")
                .param("fixture-context", ADVISOR_CONTEXT));
    }

    private static void await(CyclicBarrier barrier) throws IOException {
        try {
            barrier.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted parallel test fixture", failure);
        } catch (java.util.concurrent.BrokenBarrierException | java.util.concurrent.TimeoutException failure) {
            throw new IOException("Searches did not overlap", failure);
        }
    }

    // Spring AI 1.1 adds an Advisor convention argument without keeping the 1.0 overload.
    static ChatClient.Builder clientBuilder(ChatModel model, ObservationRegistry registry) {
        try {
            try {
                return (ChatClient.Builder) ChatClient.class.getMethod("builder", ChatModel.class,
                        ObservationRegistry.class, ChatClientObservationConvention.class,
                        AdvisorObservationConvention.class).invoke(null, model, registry, null, null);
            } catch (NoSuchMethodException oldVersion) {
                return (ChatClient.Builder) ChatClient.class.getMethod("builder", ChatModel.class,
                        ObservationRegistry.class, ChatClientObservationConvention.class)
                        .invoke(null, model, registry, null);
            }
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("Could not create the real ChatClient fixture", failure);
        }
    }

    private static void reply(HttpExchange request, String body) throws IOException {
        reply(request, 200, body);
    }

    private static void reply(HttpExchange request, int status, String body) throws IOException {
        reply(request, status, "application/json", body);
    }

    private static void reply(HttpExchange request, int status, String contentType, String body) throws IOException {
        request.getRequestBody().readAllBytes();
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        request.getResponseHeaders().set("Content-Type", contentType);
        request.sendResponseHeaders(status, bytes.length);
        try (var output = request.getResponseBody()) {
            output.write(bytes);
        }
    }
}
