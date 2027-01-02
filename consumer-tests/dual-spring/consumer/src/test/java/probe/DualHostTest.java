package probe;

import com.sun.net.httpserver.HttpExchange;
import io.github.chomingi.langfuse.otel.LangfuseOtel;
import com.sun.net.httpserver.HttpServer;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.TraceId;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import io.opentelemetry.sdk.trace.samplers.SamplingDecision;
import io.opentelemetry.api.baggage.Baggage;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceRequest;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.SpanProcessor;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.SpringBootVersion;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.*;

/** Consumer code registers no OpenTelemetry SDK, registry, tracer, or integration handler. */
class DualHostTest {
    private static final String RESPONSE = """
            {"id":"synthetic-final","object":"chat.completion","created":1,"model":"gpt-4o-mini",
             "choices":[{"index":0,"message":{"role":"assistant","content":"private-fixture-answer"},"finish_reason":"stop"}],
             "usage":{"prompt_tokens":11,"completion_tokens":7,"total_tokens":18}}
            """;
    private static final String LF_PATH = "/proj/api/public/otel/v1/traces";
    private static final String BASIC = "Basic " + Base64.getEncoder()
            .encodeToString("pk-local:sk-local".getBytes(StandardCharsets.UTF_8));
    private static final String VERSION_HEADER = "x-langfuse-ingestion-version";

    @SpringBootConfiguration
    @EnableAutoConfiguration
    static class App {}

    @Test void additionalExportsRealModelWithoutHostExporter() throws Exception {
        verify(false, false, true);
    }

    @Test void starterAddsAnIndependentFilteredCopyAlongsideExistingApm() throws Exception {
        verify(true, false, true);
    }

    @Test void baselineOnlySeesTheFirstBatch() throws Exception {
        verify(true, true, false);
    }

    @Test void lateParentInASeparateBatchIsRecovered() throws Exception {
        verify(true, true, true);
    }

    private static void verify(boolean withApm, boolean split, boolean follow) throws Exception {
        verify(withApm, split, follow, false);
    }

    static void verify(boolean withApm, boolean split, boolean follow, boolean docker) throws Exception {
        try (Wire wire = new Wire()) {
            String version = SpringBootVersion.getVersion();
            String provider = wire.url + (version.startsWith("4.") ? "/v1" : "");
            var settings = new ArrayList<>(List.of(
                    "--spring.main.banner-mode=off", "--spring.config.name=dual-local-fixture",
                    "--spring.ai.openai.api-key=fixture-only", "--spring.ai.openai.base-url=" + provider,
                    "--spring.ai.openai.chat.model=gpt-4o-mini",
                    "--management.tracing.sampling.probability=1.0",
                    "--langfuse.otel-mode=additional", "--langfuse.allowed-models=gpt-4o-mini"));
            if (docker) {
                // Use the ephemeral project's credentials from the environment, never command-line secrets.
                String host = System.getenv("LANGFUSE_HOST");
                assertTrue(host != null && host.matches("https://127[.]0[.]0[.]1:[0-9]{1,5}"));
                settings.add("--langfuse.host=" + host);
                settings.add("--langfuse.public-key=${LANGFUSE_PUBLIC_KEY}");
                settings.add("--langfuse.secret-key=${LANGFUSE_SECRET_KEY}");
            } else {
                settings.addAll(List.of("--langfuse.host=" + wire.url + "/proj",
                        "--langfuse.public-key=pk-local", "--langfuse.secret-key=sk-local",
                        "--langfuse.allow-insecure-http-for-development=true"));
            }
            if (!follow) settings.add("--langfuse.follow-late-parents=false");
            if (withApm) {
                // Use the host's own Spring Boot exporter as the control. No tracing beans in this app.
                String prefix = version.startsWith("4.") ? "--management.opentelemetry.tracing.export.otlp."
                        : "--management.otlp.tracing.";
                settings.add(prefix + "endpoint=" + wire.url + "/apm/v1/traces");
                settings.add(prefix + "headers.x-apm-marker=only-apm");
            }

            String traceId, rootId, dbId;
            try (var ctx = new SpringApplicationBuilder(App.class).web(WebApplicationType.NONE)
                    .run(settings.toArray(String[]::new))) {
                var side = ctx.getBean("langfuseDedicatedProcessor", SpanProcessor.class);
                assertEquals(1, ctx.getBeansOfType(SpanProcessor.class).values().stream()
                        .filter(side.getClass()::isInstance).count());
                var model = ctx.getBean(ChatModel.class);
                assertTrue(model.getClass().getName().contains("OpenAiChatModel"), model.getClass().getName());
                var tracer = ctx.getBean(OpenTelemetry.class).getTracer("test.host");
                var root = tracer.spanBuilder("GET /private-fixture-url").setSpanKind(SpanKind.SERVER)
                        .setAttribute("private.tag", "private-fixture-root").startSpan();
                rootId = root.getSpanContext().getSpanId();
                traceId = root.getSpanContext().getTraceId();
                try (var rootScope = root.makeCurrent();
                     var baggage = Baggage.builder().put("account", "private-fixture-account").build().makeCurrent()) {
                    var db = tracer.spanBuilder("unrelated-sql").setAttribute("db.statement", "private-fixture-sql")
                            .startSpan();
                    dbId = db.getSpanContext().getSpanId();
                    db.end();
                    var answer = model.call(new Prompt("private-fixture-question"));
                    assertEquals("private-fixture-answer", answer.getResult().getOutput().getText());
                    assertEquals(18, answer.getMetadata().getUsage().getTotalTokens().intValue());
                    assertEquals(rootId, Span.current().getSpanContext().getSpanId());
                    if (split) {
                        assertTrue(ctx.getBean(SdkTracerProvider.class).forceFlush().join(10, TimeUnit.SECONDS).isSuccess());
                        if (!docker) {
                            assertEquals(1, wire.langfuse.size(), "model sent immediately while root is open");
                            assertFalse(read(wire.langfuse, true).containsKey(rootId));
                        }
                    }
                } finally {
                    root.end();
                }
                assertFalse(Span.current().getSpanContext().isValid());
                assertTrue(ctx.getBean(SdkTracerProvider.class).forceFlush().join(10, TimeUnit.SECONDS).isSuccess());
                if (!docker) assertFalse(wire.langfuse.isEmpty(), "no Langfuse payload after forceFlush");
                assertEquals(withApm, !wire.apm.isEmpty(), "unexpected APM delivery");
                if (split && withApm) {
                    // Consecutive flushes can share a completion. Observe the late root before closing the host exporter.
                    assertTrue(wire.splitApmBatches.await(10, TimeUnit.SECONDS), "missing second APM batch");
                    assertTrue(read(wire.apm, false).containsKey(rootId), "APM root missing before shutdown");
                }
            }

            // Evaluate after closing the application too, to catch accidental re-sends at shutdown.
            assertEquals(1, wire.provider.size(), "one billable request");
            assertTrue(wire.provider.get(0).contains("private-fixture-question"));
            assertTrue(wire.unexpected.isEmpty(), wire.unexpected.toString());
            var apm = read(wire.apm, false);
            if (docker) {
                // Capture the expected IDs independently from the application's own exporter.
                var calls = apm.values().stream()
                        .filter(s -> s.attributes.containsKey("gen_ai.usage.input_tokens")).toList();
                assertEquals(1, calls.size());
                var call = calls.get(0);
                assertEquals(traceId, apm.get(rootId).trace);
                assertEquals(rootId, apm.get(dbId).parent);
                assertEquals(traceId, call.trace);
                assertEquals(rootId, call.parent);
                assertEquals("11", call.attributes.get("gen_ai.usage.input_tokens"));
                assertEquals("7", call.attributes.get("gen_ai.usage.output_tokens"));
                System.out.printf("DUAL_SENT %s %s %s %s%n", version.split("[.]")[0], traceId, rootId, call.id);
                return;
            }
            var lf = read(wire.langfuse, true);
            System.out.printf("DUAL_PROBE boot=%s apm=%s split=%s follow=%s calls=%d lf=%d host=%d lfBatches=%d hostBatches=%d%n",
                    version, withApm, split, follow, wire.provider.size(), lf.size(), apm.size(),
                    wire.langfuse.size(), wire.apm.size());
            var models = lf.values().stream()
                    .filter(s -> "generation".equals(s.attributes.get("langfuse.observation.type"))).toList();
            assertEquals(1, models.size(), "one generation, not one per instrumentation layer");
            var model = models.get(0);
            assertEquals("gpt-4o-mini", model.attributes.get("gen_ai.request.model"));
            assertEquals("11", model.attributes.get("gen_ai.usage.input_tokens"));
            assertEquals("7", model.attributes.get("gen_ai.usage.output_tokens"));
            assertEquals("18", model.attributes.get("gen_ai.usage.total_tokens"));
            assertFalse(lf.containsKey(dbId));
            if (split && !follow) {
                assertTrue(apm.containsKey(rootId));
                assertEquals(rootId, model.parent);
                assertFalse(lf.containsKey(rootId), "batch-local control must lose the late parent");
                assertEquals(1, lf.size());
                return;
            }
            if (split) assertEquals(2, wire.langfuse.size(), "root sent on separate flush");
            assertTrue(lf.containsKey(rootId), "missing HTTP parent");
            assertEquals("", lf.get(rootId).parent);
            var chain = new java.util.HashSet<String>();
            for (String id = model.id; !id.isEmpty(); id = lf.get(id).parent) {
                assertTrue(lf.containsKey(id), "orphan " + id);
                assertTrue(chain.add(id), "cycle " + id);
                assertEquals(traceId, lf.get(id).trace);
            }
            assertEquals(chain, lf.keySet(), "only model and its ancestors belong in Langfuse");
            if (withApm) {
                assertTrue(apm.keySet().containsAll(lf.keySet()), "APM lost original span(s)");
                assertEquals("private-fixture-root", apm.get(rootId).attributes.get("private.tag"));
                assertEquals("GET /private-fixture-url", apm.get(rootId).name);
                assertEquals(rootId, apm.get(dbId).parent);
                assertEquals("private-fixture-sql", apm.get(dbId).attributes.get("db.statement"));
                for (var s : lf.values()) {
                    var original = apm.get(s.id);
                    assertEquals(original.trace, s.trace);
                    assertEquals(original.parent, s.parent);
                }
                assertEquals("11", apm.get(model.id).attributes.get("gen_ai.usage.input_tokens"));
                assertEquals("7", apm.get(model.id).attributes.get("gen_ai.usage.output_tokens"));
            } else {
                assertTrue(apm.isEmpty());
            }
        }
    }

    @Test void additionalLeavesBootSamplingUntouched() throws Exception {
        try (Wire wire = new Wire(); var ctx = start(wire, false, Credentials.BOTH, "--langfuse.otel-mode=additional")) {
            assertEquals(LangfuseOtel.OpenTelemetryOwnership.EXTERNAL,
                    ctx.getBean(LangfuseOtel.class).getOpenTelemetryOwnership());
            var sampler = ctx.getBean(Sampler.class);
            var rng = new java.util.Random(20261226L);
            int kept = 0;
            for (int i = 0; i < 10_000; i++) {
                var trace = TraceId.fromLongs(rng.nextLong(), rng.nextLong());
                var decision = sampler.shouldSample(Context.root(), trace, "root", SpanKind.SERVER,
                        Attributes.empty(), List.of()).getDecision();
                if (decision == SamplingDecision.RECORD_AND_SAMPLE) kept++;
            }
            System.out.printf("SAMPLER boot=%s recorded=%d attempts=10000%n", SpringBootVersion.getVersion(), kept);
            assertTrue(kept > 800 && kept < 1200, "unexpected host default ratio");
        }
    }

    private enum Credentials { BOTH, PUBLIC_ONLY, NONE }

    @Test void defaultModeWithoutCredentialsKeepsTheHostSdk() throws Exception {
        verifyHostOnly(Credentials.NONE);
    }

    @Test void defaultModeWithKeysKeepsBoot3ExternalAndEnablesBoot4Additional() throws Exception {
        if (SpringBootVersion.getVersion().startsWith("3.")) {
            verifyHostOnly(Credentials.BOTH);
            return;
        }
        try (Wire wire = new Wire(); var ctx = start(wire, true, Credentials.BOTH)) {
            assertEquals(LangfuseOtel.OpenTelemetryOwnership.EXTERNAL,
                    ctx.getBean(LangfuseOtel.class).getOpenTelemetryOwnership());
            ctx.getBean(ChatModel.class).call(new Prompt("test"));
            assertTrue(ctx.getBean(SdkTracerProvider.class).forceFlush().join(10, TimeUnit.SECONDS).isSuccess());
            assertEquals(1, wire.provider.size());
            var lf = read(wire.langfuse, true);
            assertEquals(1, lf.size());
            assertTrue(read(wire.apm, false).keySet().containsAll(lf.keySet()));
        }
    }

    @Test void additionalRespectsHostSamplerWhenItDropsEverything() throws Exception {
        try (Wire wire = new Wire()) {
            try (var ctx = start(wire, true, Credentials.BOTH, "--langfuse.otel-mode=additional",
                    "--management.tracing.sampling.probability=0.0")) {
                ctx.getBean(ChatModel.class).call(new Prompt("test"));
                assertTrue(ctx.getBean(SdkTracerProvider.class).forceFlush().join(10, TimeUnit.SECONDS).isSuccess());
            }
            assertEquals(1, wire.provider.size());
            assertTrue(wire.apm.isEmpty());
            assertTrue(wire.langfuse.isEmpty());
        }
    }

    @Test void optOutLeavesOnlyTheHostExporter() throws Exception {
        verifyHostOnly(Credentials.BOTH, "--langfuse.enabled=false");
    }

    @Test void externalCollectorModeDoesNotSendASecondCopy() throws Exception {
        verifyHostOnly(Credentials.BOTH, "--langfuse.otel-mode=external");
    }

    @Test void missingSecretCannotActivateSideExport() throws Exception {
        try (Wire wire = new Wire()) {
            var cause = assertThrows(RuntimeException.class, () -> {
                try (var ignored = start(wire, true, Credentials.PUBLIC_ONLY, "--langfuse.otel-mode=additional")) {
                    fail("additional mode accepted missing credentials");
                }
            });
            Throwable root = cause;
            while (root.getCause() != null) root = root.getCause();
            assertTrue(root.getMessage().contains("Missing Langfuse credentials"), root.toString());
            assertTrue(wire.langfuse.isEmpty());
        }
    }

    @Test void standaloneExportsIndependentlyWhenBootDropsHostRoots() throws Exception {
        try (Wire wire = new Wire()) {
            String ownedId;
            try (var ctx = start(wire, true, Credentials.BOTH, "--langfuse.otel-mode=standalone",
                    "--management.tracing.sampling.probability=0.0")) {
                assertFalse(ctx.containsBean("langfuseDedicatedProcessor"));
                var client = ctx.getBean(LangfuseOtel.class);
                assertEquals(LangfuseOtel.OpenTelemetryOwnership.OWNED, client.getOpenTelemetryOwnership());
                var host = ctx.getBean(OpenTelemetry.class).getTracer("test.host").spanBuilder("host").startSpan();
                try {
                    assertFalse(host.isRecording());
                } finally {
                    host.end();
                }
                var owned = client.getTracer().spanBuilder("standalone").startSpan();
                try {
                    ownedId = owned.getSpanContext().getSpanId();
                    assertTrue(owned.isRecording());
                } finally {
                    owned.end();
                }
                var chat = ctx.getBean(ChatModel.class);
                assertEquals(18, chat.call(new Prompt("test")).getMetadata().getUsage().getTotalTokens().intValue());
                client.flush();
                assertTrue(ctx.getBean(SdkTracerProvider.class).forceFlush().join(10, TimeUnit.SECONDS).isSuccess());
            }
            assertTrue(wire.unexpected.isEmpty(), wire.unexpected.toString());
            var lf = read(wire.langfuse, true);
            var hostSpans = read(wire.apm, false);
            assertEquals(2, lf.size());
            assertTrue(lf.containsKey(ownedId));
            assertEquals(1, wire.provider.size());
            var generations = lf.values().stream()
                    .filter(s -> "generation".equals(s.attributes.get("langfuse.observation.type"))).toList();
            assertEquals(1, generations.size());
            var generation = generations.get(0);
            assertEquals("11", generation.attributes.get("gen_ai.usage.input_tokens"));
            assertEquals("7", generation.attributes.get("gen_ai.usage.output_tokens"));
            assertEquals("18", generation.attributes.get("gen_ai.usage.total_tokens"));
            if (SpringBootVersion.getVersion().startsWith("4.")) {
                assertTrue(hostSpans.isEmpty());
            } else {
                // Boot 3's decorator activates the owned span. The host parent-based sampler
                // inherits its decision, even when the host samples zero independent roots.
                for (var span : hostSpans.values()) {
                    var visited = new java.util.HashSet<String>();
                    for (var current = span; ; current = hostSpans.get(current.parent)) {
                        assertNotNull(current, "orphan APM span");
                        assertTrue(visited.add(current.id), "cycle in host spans");
                        assertFalse(lf.containsKey(current.id));
                        assertEquals(generation.trace, current.trace);
                        if (generation.id.equals(current.parent)) break;
                    }
                }
            }
            System.out.printf("STANDALONE boot=%s hostRootRate=0 owned=%d generations=1 hostDescendants=%d%n",
                    SpringBootVersion.getVersion(), lf.size(), hostSpans.size());
        }
    }

    private static void verifyHostOnly(Credentials keys, String... extra) throws Exception {
        try (Wire wire = new Wire(); var ctx = start(wire, true, keys, extra)) {
            assertFalse(ctx.containsBean("langfuseDedicatedProcessor"));
            if (Arrays.asList(extra).contains("--langfuse.enabled=false")) {
                assertTrue(ctx.getBeansOfType(LangfuseOtel.class).isEmpty());
            } else {
                assertEquals(LangfuseOtel.OpenTelemetryOwnership.EXTERNAL,
                        ctx.getBean(LangfuseOtel.class).getOpenTelemetryOwnership());
            }
            var chat = ctx.getBean(ChatModel.class);
            assertEquals(18, chat.call(new Prompt("test")).getMetadata().getUsage().getTotalTokens().intValue());
            assertTrue(ctx.getBean(SdkTracerProvider.class).forceFlush().join(10, TimeUnit.SECONDS).isSuccess());
            assertEquals(0, wire.langfuse.size());
            assertFalse(wire.apm.isEmpty());
            for (var batch : wire.apm) {
                assertNull(batch.auth);
                assertNull(batch.version);
                assertEquals("only-apm", batch.marker);
            }
            assertEquals(1, wire.provider.size());
        }
    }

    @Test void aRejectedLangfuseBatchDoesNotBreakTheNextRequestOrApm() throws Exception {
        try (Wire wire = new Wire(); var ctx = start(wire, true, Credentials.BOTH, "--langfuse.otel-mode=additional")) {
            var chat = ctx.getBean(ChatModel.class);
            var provider = ctx.getBean(SdkTracerProvider.class);
            for (int status : new int[]{400, 200}) {
                wire.responseStatus = status;
                assertEquals(18, chat.call(new Prompt("test")).getMetadata().getUsage().getTotalTokens().intValue());
                // A flush is a queue boundary, not a delivery receipt. Assert wire observations below.
                assertTrue(provider.forceFlush().join(10, TimeUnit.SECONDS).isDone());
            }
            var lf = read(wire.langfuse, true);
            var apm = read(wire.apm, false);
            assertEquals(2, wire.provider.size());
            assertEquals(2, wire.langfuse.size());
            assertEquals(2, lf.size());
            assertEquals(2, wire.apm.size());
            assertTrue(apm.keySet().containsAll(lf.keySet()));
            System.out.printf("REJECT boot=%s attempted=2 rejected=1 nextAccepted=1 apmBatches=2%n",
                    SpringBootVersion.getVersion());
        }
    }

    private static org.springframework.context.ConfigurableApplicationContext start(Wire wire, boolean apm,
            Credentials keys, String... extra) {
        boolean four = SpringBootVersion.getVersion().startsWith("4.");
        var props = new ArrayList<>(List.of("--spring.main.banner-mode=off",
                "--spring.config.name=dual-local-fixture", "--spring.ai.openai.api-key=fixture-only",
                "--spring.ai.openai.base-url=" + wire.url + (four ? "/v1" : ""),
                "--langfuse.host=" + wire.url + "/proj",
                "--langfuse.allow-insecure-http-for-development=true"));
        if (keys != Credentials.NONE) props.add("--langfuse.public-key=pk-local");
        if (keys == Credentials.BOTH) props.add("--langfuse.secret-key=sk-local");
        if (apm) {
            String prefix = four ? "--management.opentelemetry.tracing.export.otlp." : "--management.otlp.tracing.";
            if (Arrays.stream(extra).noneMatch(p -> p.startsWith("--management.tracing.sampling.probability="))) {
                props.add("--management.tracing.sampling.probability=1.0");
            }
            props.add(prefix + "endpoint=" + wire.url + "/apm/v1/traces");
            props.add(prefix + "headers.x-apm-marker=only-apm");
        }
        props.add("--spring.ai.openai.chat.model=gpt-4o-mini");
        props.add("--langfuse.allowed-models=gpt-4o-mini");
        props.addAll(List.of(extra));
        return new SpringApplicationBuilder(App.class).web(WebApplicationType.NONE).run(props.toArray(String[]::new));
    }

    private record Received(String path, String auth, String version, String marker, String type, byte[] body) {}
    private record Item(String id, String trace, String parent, String name, Map<String, String> attributes) {}

    private static Map<String, Item> read(List<Received> batches, boolean lf) throws Exception {
        var result = new LinkedHashMap<String, Item>();
        for (var r : batches) {
            assertEquals(lf ? LF_PATH : "/apm/v1/traces", r.path);
            assertEquals(lf ? BASIC : null, r.auth);
            assertEquals(lf ? "4" : null, r.version);
            assertEquals(lf ? null : "only-apm", r.marker);
            assertTrue(r.type.startsWith("application/x-protobuf"), r.type);
            var raw = new String(r.body, StandardCharsets.ISO_8859_1);
            assertFalse(raw.contains("sk-local"));
            assertFalse(raw.contains(BASIC));
            if (lf) assertFalse(raw.contains("private-fixture-"), "private content in Langfuse wire payload");
            else assertFalse(raw.contains("langfuse."), "Langfuse metadata leaked into APM");
            var request = ExportTraceServiceRequest.parseFrom(r.body);
            var hex = HexFormat.of();
            for (var resource : request.getResourceSpansList()) {
                for (var scope : resource.getScopeSpansList()) {
                    for (var s : scope.getSpansList()) {
                        var attrs = s.getAttributesList().stream().collect(Collectors.toMap(
                                kv -> kv.getKey(), kv -> kv.getValue().hasIntValue()
                                        ? Long.toString(kv.getValue().getIntValue()) : kv.getValue().getStringValue()));
                        var item = new Item(hex.formatHex(s.getSpanId().toByteArray()),
                                hex.formatHex(s.getTraceId().toByteArray()),
                                hex.formatHex(s.getParentSpanId().toByteArray()), s.getName(), attrs);
                        assertNull(result.putIfAbsent(item.id, item), "duplicate wire ID " + item.id);
                    }
                }
            }
        }
        return result;
    }

    private static final class Wire implements AutoCloseable {
        final HttpServer server;
        volatile int responseStatus = 200;
        final String url;
        final List<String> unexpected = new CopyOnWriteArrayList<>();
        final List<String> provider = new CopyOnWriteArrayList<>();
        final List<Received> langfuse = new CopyOnWriteArrayList<>(), apm = new CopyOnWriteArrayList<>();
        final CountDownLatch splitApmBatches = new CountDownLatch(2);

        Wire() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
            url = "http://127.0.0.1:" + server.getAddress().getPort();
            server.createContext("/", this::handle);
            server.start();
        }

        private void handle(HttpExchange exchange) throws IOException {
            try (exchange) {
                var body = exchange.getRequestBody().readAllBytes();
                String path = exchange.getRequestURI().getRawPath();
                if (!"POST".equals(exchange.getRequestMethod())) {
                    unexpected.add(exchange.getRequestMethod() + " " + path);
                    exchange.sendResponseHeaders(405, -1);
                } else if ("/v1/chat/completions".equals(path)) {
                    provider.add(new String(body, StandardCharsets.UTF_8));
                    var bytes = RESPONSE.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                } else if (Set.of(LF_PATH, "/apm/v1/traces").contains(path)) {
                    var h = exchange.getRequestHeaders();
                    if ("gzip".equalsIgnoreCase(h.getFirst("Content-Encoding"))) {
                        try (var decoded = new GZIPInputStream(new ByteArrayInputStream(body))) {
                            body = decoded.readAllBytes();
                        }
                    }
                    (LF_PATH.equals(path) ? langfuse : apm).add(new Received(path,
                            h.getFirst("Authorization"), h.getFirst(VERSION_HEADER),
                            h.getFirst("X-Apm-Marker"), h.getFirst("Content-Type"), body));
                    if ("/apm/v1/traces".equals(path)) splitApmBatches.countDown();
                    exchange.getResponseHeaders().add("Content-Type", "application/x-protobuf");
                    exchange.sendResponseHeaders(LF_PATH.equals(path) ? responseStatus : 200, -1);
                } else {
                    unexpected.add(path);
                    exchange.sendResponseHeaders(404, -1);
                }
            }
        }

        @Override public void close() { server.stop(0); }
    }
}
