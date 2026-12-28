package probe;

import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.DefaultChatRequestParameters;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceRequest;
import io.opentelemetry.proto.trace.v1.Span;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.SpringBootVersion;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class MixedTest {
    @SpringBootConfiguration @EnableAutoConfiguration static class App {
        // The two official OpenAI starters otherwise claim the same "openAiChatModel" name.
        // Leave global overrides disabled. This is the application's explicit provider choice.
        @org.springframework.context.annotation.Bean
        dev.langchain4j.model.chat.ChatModel lcOpenAiModel(
                @org.springframework.beans.factory.annotation.Value("${fixture.lc.url}") String url,
                List<dev.langchain4j.model.chat.listener.ChatModelListener> listeners) {
            return dev.langchain4j.model.openai.OpenAiChatModel.builder()
                    .baseUrl(url).apiKey("fixture-only").modelName("gpt-4o-mini").maxRetries(0)
                    .listeners(listeners).build();
        }
    }

    @Test void twoNativeClientsInOneMicrometerObservation() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 16);
        var bodies = new CopyOnWriteArrayList<byte[]>();
        var calls = new CopyOnWriteArrayList<String>();
        server.createContext("/v1/chat/completions", e -> {
            try (e) {
                String body = new String(e.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                boolean ai = body.contains("synthetic-spring-request");
                calls.add(ai ? "spring" : body.contains("synthetic-lc-request") ? "lc" : "unexpected");
                String response = """
                    {"id":"fixture-%d","object":"chat.completion","created":5,"model":"gpt-4o-mini",
                     "choices":[{"index":0,"message":{"role":"assistant","content":"synthetic-answer"},"finish_reason":"stop"}],
                     "usage":{"prompt_tokens":%d,"completion_tokens":%d,"total_tokens":%d}}
                    """.formatted(calls.size(), ai ? 11 : 4, ai ? 7 : 5, ai ? 18 : 9);
                byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
                e.getResponseHeaders().add("Content-Type", "application/json");
                e.sendResponseHeaders(200, bytes.length);
                e.getResponseBody().write(bytes);
            }
        });
        server.createContext("/api/public/otel/v1/traces", e -> {
            try (e) {
                bodies.add(e.getRequestBody().readAllBytes());
                e.getResponseHeaders().add("Content-Type", "application/x-protobuf");
                e.sendResponseHeaders(200, -1);
            }
        });
        server.start();
        String url = "http://127.0.0.1:" + server.getAddress().getPort();
        String version = SpringBootVersion.getVersion();
        try (var ctx = new SpringApplicationBuilder(App.class).web(WebApplicationType.NONE).run(
                "--spring.main.banner-mode=off", "--spring.config.name=dual-local-fixture",
                "--spring.ai.openai.base-url=" + url + (version.startsWith("4.") ? "/v1" : ""),
                "--spring.ai.openai.api-key=fixture-only", "--spring.ai.openai.chat.model=gpt-4o-mini",
                "--fixture.lc.url=" + url + "/v1",
                "--management.tracing.sampling.probability=1.0",
                "--langfuse.otel-mode=additional", "--langfuse.allowed-models=gpt-4o-mini",
                "--langfuse.host=" + url, "--langfuse.public-key=pk-local", "--langfuse.secret-key=sk-local",
                "--langfuse.allow-insecure-http-for-development=true")) {
            var spring = ctx.getBean(ChatModel.class);
            var lc = ctx.getBean(dev.langchain4j.model.chat.ChatModel.class);
            assertEquals(1, lc.listeners().size());
            assertEquals(1, ctx.getBeansOfType(SdkTracerProvider.class).size());
            Observation.createNotStarted("synthetic-business-request", ctx.getBean(ObservationRegistry.class)).observe(() -> {
                var first = spring.call(new Prompt("synthetic-spring-request"));
                assertEquals(18, first.getMetadata().getUsage().getTotalTokens().intValue());
                var second = lc.chat(ChatRequest.builder().messages(UserMessage.from("synthetic-lc-request"))
                        .parameters(DefaultChatRequestParameters.builder().modelName("gpt-4o-mini").build()).build());
                assertEquals(9, second.tokenUsage().totalTokenCount().intValue());
            });
            assertTrue(ctx.getBean(SdkTracerProvider.class).forceFlush().join(10, TimeUnit.SECONDS).isSuccess());
        } finally {
            server.stop(0);
        }
        assertEquals(List.of("spring", "lc"), calls);
        List<Span> spans = new ArrayList<>();
        for (byte[] b : bodies) {
            assertFalse(new String(b, StandardCharsets.ISO_8859_1).contains("synthetic-"));
            for (var r : ExportTraceServiceRequest.parseFrom(b).getResourceSpansList())
                for (var s : r.getScopeSpansList()) spans.addAll(s.getSpansList());
        }
        assertEquals(3, spans.size());
        assertEquals(1, spans.stream().map(Span::getTraceId).distinct().count());
        assertEquals(3, spans.stream().map(Span::getSpanId).distinct().count());
        var root = spans.stream().filter(s -> s.getParentSpanId().isEmpty()).findFirst().orElseThrow();
        var models = spans.stream().filter(s -> s.getParentSpanId().equals(root.getSpanId())).toList();
        assertEquals(2, models.size());
        assertEquals(Set.of("11/7", "4/5"), models.stream().map(m -> {
            var attrs = m.getAttributesList().stream().collect(Collectors.toMap(x -> x.getKey(), x -> x.getValue()));
            assertEquals("generation", attrs.get("langfuse.observation.type").getStringValue());
            return attrs.get("gen_ai.usage.input_tokens").getIntValue() + "/" + attrs.get("gen_ai.usage.output_tokens").getIntValue();
        }).collect(Collectors.toSet()));
        System.out.printf("MIXED boot=%s calls=2 sdk=1 traces=1 root=1 generations=2 input=15 output=12%n", version);
    }
}
