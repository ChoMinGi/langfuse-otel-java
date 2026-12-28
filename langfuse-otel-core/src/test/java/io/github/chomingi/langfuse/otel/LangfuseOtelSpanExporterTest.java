package io.github.chomingi.langfuse.otel;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceRequest;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LangfuseOtelSpanExporterTest {
    private static final String PATH = "/api/public/otel/v1/traces";
    private static final String PUBLIC = "pk-local-fixture";
    private static final String SECRET = "sk-local-fixture";
    private static final String PROJECT = "local.project-1";
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    @Test
    void resolvesEndpointWithoutRequiringCredentialsOrStartingAnExporter() {
        assertThat(LangfuseOtel.builder().otlpTracesEndpoint()).isEqualTo("https://cloud.langfuse.com" + PATH);
        assertThat(LangfuseOtel.builder().host("https://localhost:8443/team%20one///").otlpTracesEndpoint())
                .isEqualTo("https://localhost:8443/team%20one" + PATH);
        assertThat(LangfuseOtel.builder().host("http://[::1]:4318/")
                .allowInsecureHttpForDevelopment(true).otlpTracesEndpoint())
                .isEqualTo("http://[::1]:4318" + PATH);
    }

    @Test
    void hostManagedExporterUsesBasicWithoutProjectHeader() throws Exception {
        Headers headers = exportOnLoopback(LangfuseOtel.builder().publicKey(PUBLIC).secretKey(SECRET));
        String basic = Base64.getEncoder().encodeToString((PUBLIC + ":" + SECRET).getBytes(StandardCharsets.UTF_8));
        assertThat(headers.get("Authorization")).containsExactly("Basic " + basic);
        assertThat(headers.containsKey("langfuse-project-id")).isFalse();
    }

    @Test
    void hostManagedExporterUsesBearerAndProjectHeader() throws Exception {
        Headers headers = exportOnLoopback(LangfuseOtel.builder().projectId(PROJECT).secretKey(SECRET));
        assertThat(headers.get("Authorization")).containsExactly("Bearer " + SECRET);
        assertThat(headers.get("langfuse-project-id")).containsExactly(PROJECT);
    }

    @Test
    void exporterRejectsAbsentAndBlankCredentialsEvenWithDefaultFailSafe() {
        for (var builder : List.of(
                LangfuseOtel.builder(),
                LangfuseOtel.builder().secretKey(SECRET),
                LangfuseOtel.builder().publicKey(" ").secretKey(SECRET),
                LangfuseOtel.builder().publicKey(PUBLIC),
                LangfuseOtel.builder().publicKey(PUBLIC).secretKey(" "),
                LangfuseOtel.builder().projectId(PROJECT),
                LangfuseOtel.builder().projectId(PROJECT).secretKey(""))) {
            assertThatThrownBy(() -> builder.buildSpanExporter(TIMEOUT))
                    .isInstanceOf(IllegalArgumentException.class).hasMessage("Missing Langfuse credentials");
        }
    }

    @Test
    void exporterRejectsMixedCredentialsAndInvalidBearerHeadersWithoutEchoingValues() {
        for (var builder : List.of(
                LangfuseOtel.builder().publicKey(PUBLIC).secretKey(SECRET).projectId(PROJECT),
                LangfuseOtel.builder().secretKey(SECRET).projectId(""),
                LangfuseOtel.builder().secretKey(SECRET).projectId(PROJECT + "\r\nX-Test: value"),
                LangfuseOtel.builder().secretKey(SECRET + "\r\nX-Test: value").projectId(PROJECT))) {
            assertThatThrownBy(() -> builder.buildSpanExporter(TIMEOUT))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageNotContaining(SECRET).hasMessageNotContaining(PUBLIC)
                    .hasMessageNotContaining(PROJECT).hasMessageNotContaining("X-Test");
        }
    }

    @Test
    void bothMethodsEnforceTheSameHostPolicy() {
        var builder = LangfuseOtel.builder().publicKey(PUBLIC).secretKey(SECRET);
        assertRejectedHost(builder.host("http://127.0.0.1:4318"));
        builder.allowInsecureHttpForDevelopment(true);
        assertRejectedHost(builder.host(null));
        for (String host : List.of("", "/relative", "https:///no-host", "ftp://localhost",
                "http://example.invalid", "https://localhost:65536", "https://user:password@localhost",
                "https://localhost?param=1", "https://localhost#fragment")) {
            assertRejectedHost(builder.host(host));
        }
    }

    private static void assertRejectedHost(LangfuseOtel.Builder builder) {
        assertThatThrownBy(builder::otlpTracesEndpoint).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> builder.buildSpanExporter(TIMEOUT)).isInstanceOf(IllegalArgumentException.class);
    }

    private static Headers exportOnLoopback(LangfuseOtel.Builder builder) throws Exception {
        var headers = new AtomicReference<Headers>();
        var request = new AtomicReference<String>();
        var body = new AtomicReference<byte[]>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try {
                headers.set(exchange.getRequestHeaders());
                request.set(exchange.getRequestMethod() + " " + exchange.getRequestURI());
                body.set(exchange.getRequestBody().readAllBytes());
                exchange.getResponseHeaders().set("Content-Type", "application/x-protobuf");
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().close();
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/self-hosted";
            builder.host(base + "/").allowInsecureHttpForDevelopment(true);
            assertThat(builder.otlpTracesEndpoint()).isEqualTo(base + PATH);
            try (var provider = SdkTracerProvider.builder()
                    .addSpanProcessor(SimpleSpanProcessor.create(builder.buildSpanExporter(TIMEOUT))).build()) {
                provider.get("host").spanBuilder("host-managed-span").setNoParent().startSpan().end();
                assertThat(provider.forceFlush().join(10, TimeUnit.SECONDS).isSuccess()).isTrue();
            }
            assertThat(request.get()).isEqualTo("POST /self-hosted" + PATH);
            assertThat(headers.get().get("x-langfuse-ingestion-version")).containsExactly("4");
            assertThat(headers.get().getFirst("Content-Type")).startsWith("application/x-protobuf");
            assertThat(ExportTraceServiceRequest.parseFrom(body.get()).getResourceSpans(0)
                    .getScopeSpans(0).getSpans(0).getName()).isEqualTo("host-managed-span");
            return headers.get();
        } finally {
            server.stop(0);
        }
    }
}
