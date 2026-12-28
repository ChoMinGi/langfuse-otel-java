package probe;

import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.listener.ChatModelListener;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.DefaultChatRequestParameters;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.observation.listener.ObservationChatModelListener;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceRequest;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.SpringBootVersion;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.ByteArrayInputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.*;

/** Exercises LangChain4j's real listener callbacks and Observation module, without a remote model. */
class LangchainHostTest {
    private static final String MODEL = "gpt-4o-mini";
    private static final String PROMPT = "private-synthetic-input";
    private static final String ANSWER = "private-synthetic-output";

    @SpringBootConfiguration
    @EnableAutoConfiguration
    static class Host {
        // Mirror the listener-list injection normally supplied by the vendor's Spring Boot starter.
        @Bean
        ChatModel localLangchainModel(List<ChatModelListener> listeners) {
            return new ChatModel() {
                @Override public List<ChatModelListener> listeners() { return listeners; }
                @Override public ChatResponse doChat(ChatRequest request) {
                    return ChatResponse.builder().modelName(MODEL).id("fixture-id")
                            .tokenUsage(new TokenUsage(4, 5, 9)).aiMessage(AiMessage.from(ANSWER)).build();
                }
            };
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class ExistingObservation {
        @Bean
        ObservationChatModelListener existingListener(ObservationRegistry observations, MeterRegistry meters) {
            return new ObservationChatModelListener(observations, meters);
        }
    }

    @Test void addsNativeListenerAndMapsUsage() throws Exception { exercise(false); }
    @Test void retainsExistingNativeListenerWithoutDuplicatingSpans() throws Exception { exercise(true); }

    private void exercise(boolean alreadyInstrumented) throws Exception {
        var receiver = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 4);
        var batches = new CopyOnWriteArrayList<byte[]>();
        receiver.createContext("/proj/api/public/otel/v1/traces", exchange -> {
            try (exchange) {
                byte[] bytes = exchange.getRequestBody().readAllBytes();
                if ("gzip".equalsIgnoreCase(exchange.getRequestHeaders().getFirst("Content-Encoding"))) {
                    try (var stream = new GZIPInputStream(new ByteArrayInputStream(bytes))) {
                        bytes = stream.readAllBytes();
                    }
                }
                batches.add(bytes);
                exchange.getResponseHeaders().add("Content-Type", "application/x-protobuf");
                exchange.sendResponseHeaders(200, -1);
            }
        });
        receiver.start();
        String loopback = "http://127.0.0.1:" + receiver.getAddress().getPort();
        var app = new SpringApplicationBuilder(Host.class).web(WebApplicationType.NONE);
        if (alreadyInstrumented) app.sources(ExistingObservation.class);
        try (var ctx = app.run("--spring.main.banner-mode=off", "--spring.config.name=dual-local-fixture",
                "--management.tracing.sampling.probability=1.0", "--langfuse.otel-mode=additional", "--langfuse.allowed-models=gpt-4o-mini",
                "--langfuse.host=" + loopback + "/proj",
                "--langfuse.allow-insecure-http-for-development=true",
                "--langfuse.public-key=pk-local", "--langfuse.secret-key=sk-local")) {
            var model = ctx.getBean(ChatModel.class);
            assertEquals(1, model.listeners().size());
            assertSame(ctx.getBean(ObservationChatModelListener.class), model.listeners().get(0));
            if (alreadyInstrumented) assertSame(ctx.getBean("existingListener"), model.listeners().get(0));
            var request = ChatRequest.builder().messages(UserMessage.from(PROMPT))
                    .parameters(DefaultChatRequestParameters.builder().modelName(MODEL).build()).build();
            ChatResponse answer = model.chat(request);
            assertEquals(ANSWER, answer.aiMessage().text());
            assertEquals(9, answer.tokenUsage().totalTokenCount().intValue());
            assertTrue(ctx.getBean(SdkTracerProvider.class).forceFlush().join(10, TimeUnit.SECONDS).isSuccess());
        } finally {
            receiver.stop(0);
        }
        var models = new java.util.ArrayList<io.opentelemetry.proto.trace.v1.Span>();
        for (byte[] bytes : batches) {
            var raw = new String(bytes, StandardCharsets.ISO_8859_1);
            assertFalse(raw.contains(PROMPT));
            assertFalse(raw.contains(ANSWER));
            for (var resource : ExportTraceServiceRequest.parseFrom(bytes).getResourceSpansList()) {
                for (var scope : resource.getScopeSpansList()) models.addAll(scope.getSpansList());
            }
        }
        assertEquals(1, models.size(), "one LC4j invocation must produce one OTLP generation");
        var attrs = models.get(0).getAttributesList().stream().collect(
                Collectors.toMap(KeyValue::getKey, KeyValue::getValue));
        assertEquals("generation", attrs.get("langfuse.observation.type").getStringValue());
        assertEquals(MODEL, attrs.get("gen_ai.request.model").getStringValue());
        assertEquals(4L, attrs.get("gen_ai.usage.input_tokens").getIntValue());
        assertEquals(5L, attrs.get("gen_ai.usage.output_tokens").getIntValue());
        System.out.printf("LANGCHAIN_HOST boot=%s listener=%s generations=1 input=4 output=5%n",
                SpringBootVersion.getVersion(), alreadyInstrumented ? "existing" : "automatic");
    }
}
