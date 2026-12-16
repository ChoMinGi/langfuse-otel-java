package io.github.chomingi.langfuse.otel;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.ByteString;
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceRequest;
import io.opentelemetry.proto.trace.v1.ResourceSpans;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.InstrumentationScope;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.trace.v1.ScopeSpans;
import io.opentelemetry.proto.trace.v1.Span;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfSystemProperty(named = "langfuse.auth.e2e", matches = "true")
class LangfuseOtlpAuthenticationIT {

    private static final String PROJECT = "langfuse-otel-java-e2e-project";
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    @Test
    void realLangfuseAcceptsBothSchemesAndKeepsProjectBoundKeyInItsOwnProject() throws Exception {
        URI host = URI.create(System.getenv("LANGFUSE_HOST"));
        assertThat(host.getScheme()).isEqualTo("https");
        assertThat(host.getHost()).isEqualTo("127.0.0.1");
        String secret = System.getenv("LANGFUSE_SECRET_KEY");
        String publicKey = System.getenv("LANGFUSE_PUBLIC_KEY");
        String basic = basic(publicKey, secret);
        ExportTraceServiceRequest fixture = fixture();
        assertThat(send(host, basic, null, fixture)).isBetween(200, 299);
        assertThat(send(host, "Bearer " + secret, PROJECT, fixture)).isBetween(200, 299);

        ExportTraceServiceRequest rejected = fixture();
        int badBasic = send(host, basic(publicKey, "sk-lf-invalid-test-key"), null, rejected);
        int badBearer = send(host, "Bearer sk-lf-invalid-test-key", PROJECT, rejected);
        assertThat(badBasic).isEqualTo(401);
        assertThat(badBearer).isEqualTo(401);

        // This fixture uses a project-bound key. 4.97.0 intentionally prioritizes its bound
        // project over the supplied header. Capture the routing outcome, not just HTTP status.
        ExportTraceServiceRequest mismatch = fixture();
        int projectMismatch = send(host, "Bearer " + secret, "unknown-synthetic-project", mismatch);
        assertThat(projectMismatch).isEqualTo(200);
        String mismatchTrace = hex(mismatch.getResourceSpans(0).getScopeSpans(0).getSpans(0).getTraceId());
        awaitObservation(host, basic, mismatchTrace);

        String basicTrace = exportOwned(host, publicKey, secret, null);
        String bearerTrace = exportOwned(host, null, secret, PROJECT);
        assertThat(bearerTrace).isNotEqualTo(basicTrace);
        awaitObservation(host, basic, basicTrace);
        awaitObservation(host, basic, bearerTrace);
        assertThat(readCount(host, basic, hex(rejected.getResourceSpans(0).getScopeSpans(0).getSpans(0).getTraceId())))
                .isZero();
        var evidence = new ObjectMapper().createObjectNode()
                .put("validBasicTraceId", basicTrace).put("validBearerTraceId", bearerTrace)
                .put("invalidBasicHttp", badBasic).put("invalidBearerHttp", badBearer)
                .put("mismatchedProjectHttp", projectMismatch).put("mismatchTraceId", mismatchTrace)
                .put("mismatchObservationCountInKeyProject", 1).put("rejectedObservationCount", 0);
        System.out.println("P0_AUTH_EVIDENCE " + evidence);
    }

    private static String exportOwned(URI host, String publicKey, String secret, String project) {
        var traceId = new AtomicReference<String>();
        try (LangfuseOtel client = LangfuseOtel.builder().publicKey(publicKey).secretKey(secret)
                .projectId(project).host(host.toString()).failSafe(false).build()) {
            client.trace(project == null ? "basic-auth-fixture" : "bearer-auth-fixture",
                    trace -> traceId.set(trace.getSpan().getSpanContext().getTraceId()));
            client.flush();
        }
        return traceId.get();
    }

    private int send(URI host, String auth, String project, ExportTraceServiceRequest payload) throws Exception {
        var request = HttpRequest.newBuilder(host.resolve("/api/public/otel/v1/traces"))
                .timeout(Duration.ofSeconds(5)).header("Authorization", auth)
                .header("Content-Type", "application/x-protobuf").header("x-langfuse-ingestion-version", "4");
        if (project != null) {
            request.header("langfuse-project-id", project);
        }
        return http.send(request.POST(HttpRequest.BodyPublishers.ofByteArray(payload.toByteArray())).build(),
                HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    private void awaitObservation(URI host, String auth, String traceId) throws Exception {
        for (int attempt = 0; attempt < 30; attempt++) {
            if (readCount(host, auth, traceId) == 1) {
                return;
            }
            Thread.sleep(1000);
        }
        throw new AssertionError("Owned export did not appear in Observations API v2: " + traceId);
    }

    private int readCount(URI host, String auth, String traceId) throws Exception {
        var request = HttpRequest.newBuilder(host.resolve(
                "/api/public/v2/observations?fields=core&traceId=" + traceId))
                .timeout(Duration.ofSeconds(5)).header("Authorization", auth).build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        return new ObjectMapper().readTree(response.body()).path("data").size();
    }

    private static String basic(String publicKey, String secretKey) {
        return "Basic " + Base64.getEncoder().encodeToString(
                (publicKey + ":" + secretKey).getBytes(StandardCharsets.UTF_8));
    }

    private static String hex(ByteString bytes) {
        StringBuilder result = new StringBuilder();
        for (byte value : bytes.toByteArray()) {
            result.append(String.format("%02x", value & 0xff));
        }
        return result.toString();
    }

    private static ByteString id(int length) {
        byte[] bytes = new byte[length];
        ThreadLocalRandom.current().nextBytes(bytes);
        return ByteString.copyFrom(bytes);
    }

    private static ExportTraceServiceRequest fixture() {
        long now = Instant.now().toEpochMilli() * 1_000_000;
        return ExportTraceServiceRequest.newBuilder()
                .addResourceSpans(ResourceSpans.newBuilder().addScopeSpans(ScopeSpans.newBuilder()
                        .setScope(InstrumentationScope.newBuilder().setName("langfuse-otel-java"))
                        .addSpans(Span.newBuilder().setTraceId(id(16)).setSpanId(id(8))
                                .addAttributes(KeyValue.newBuilder().setKey("langfuse.observation.type")
                                        .setValue(AnyValue.newBuilder().setStringValue("span")))
                                .setName("synthetic-auth-probe").setStartTimeUnixNano(now - 1_000_000)
                                .setEndTimeUnixNano(now)))).build();
    }
}
