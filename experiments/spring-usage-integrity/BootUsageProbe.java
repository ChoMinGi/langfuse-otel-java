import io.github.chomingi.langfuse.otel.spring.*;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.otel.bridge.OtelCurrentTraceContext;
import io.micrometer.tracing.otel.bridge.OtelTracer;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.tool.function.FunctionToolCallback;
import org.springframework.boot.actuate.autoconfigure.observation.ObservationAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.tracing.MicrometerTracingAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.web.client.DefaultResponseErrorHandler;
import org.springframework.web.client.ResponseErrorHandler;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

public class BootUsageProbe {
    record Input(String code) {}
    public static void main(String[] args) throws Exception {
        for (boolean enabled : new boolean[] {false, true}) run(enabled);
    }

    private static void run(boolean enabled) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger requests = new AtomicInteger();
        AtomicInteger calls = new AtomicInteger();
        server.createContext("/v1/chat/completions", e -> {
            e.getRequestBody().readAllBytes();
            String response = requests.incrementAndGet() == 1 ? """
                    {"id":"one","object":"chat.completion","created":1,"model":"gpt-4o-mini",
                     "choices":[{"index":0,"message":{"role":"assistant","tool_calls":[{"id":"foo","type":"function",
                     "function":{"name":"lookup","arguments":"{\\"code\\":\\"ABC\\"}"}}]},"finish_reason":"tool_calls"}],
                     "usage":{"prompt_tokens":5,"completion_tokens":3,"total_tokens":8}}
                    """ : """
                    {"id":"two","object":"chat.completion","created":1,"model":"gpt-4o-mini",
                     "choices":[{"index":0,"message":{"role":"assistant","content":"eligible"},"finish_reason":"stop"}],
                     "usage":{"prompt_tokens":11,"completion_tokens":7,"total_tokens":18}}
                    """;
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
            e.getResponseHeaders().set("Content-Type", "application/json");
            e.sendResponseHeaders(200, bytes.length);
            try (var out = e.getResponseBody()) { out.write(bytes); }
        });
        server.start();
        var exporter = InMemorySpanExporter.create();
        try (var provider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()) {
            var sdk = OpenTelemetrySdk.builder().setTracerProvider(provider).build();
            var registry = ObservationRegistry.create();
            var tracer = new OtelTracer(sdk.getTracer("boot"), new OtelCurrentTraceContext(), ignored -> {});
            new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(ObservationAutoConfiguration.class,
                    MicrometerTracingAutoConfiguration.class, OpenAiChatAutoConfiguration.class,
                    LangfuseOtelCoreAutoConfiguration.class, SpringAiAutoConfiguration.class))
                .withBean(ObservationRegistry.class, () -> registry)
                .withBean(Tracer.class, () -> tracer)
                .withBean(OpenTelemetry.class, () -> sdk, bean -> bean.setDestroyMethodName(""))
                .withBean(ResponseErrorHandler.class, DefaultResponseErrorHandler::new)
                .withBean(RetryTemplate.class, () -> RetryTemplate.builder().maxAttempts(1).build())
                .withBean(ToolCallingManager.class, () -> ToolCallingManager.builder().observationRegistry(registry).build())
                .withPropertyValues("spring.ai.openai.base-url=http://127.0.0.1:" + server.getAddress().getPort(),
                    "spring.ai.openai.api-key=synthetic", "langfuse.otel-mode=external",
                    "langfuse.spring-ai.instrumentation=native", "langfuse.spring-ai.usage-validation=" + enabled)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    var model = context.getBean(OpenAiChatModel.class);
                    var tool = FunctionToolCallback.builder("lookup", (Input input) -> {
                        calls.incrementAndGet();
                        return "found";
                    }).inputType(Input.class).description("Synthetic lookup").build();
                    var result = model.call(new Prompt("lookup", OpenAiChatOptions.builder()
                            .model("gpt-4o-mini").internalToolExecutionEnabled(true).toolCallbacks(tool).build()));
                    assertThat(result.getMetadata().getUsage().getTotalTokens()).isEqualTo(26);
                    assertThat(result.getResult().getOutput().getText()).isEqualTo("eligible");
                    var spans = exporter.getFinishedSpanItems().stream().filter(s -> s.getName().startsWith("chat ")).toList();
                    assertThat(spans).hasSize(2);
                    assertThat(calls).hasValue(1);
                    assertThat(requests).hasValue(2);
                    var totals = spans.stream().map(s -> s.getAttributes().get(AttributeKey.stringKey("gen_ai.usage.total_tokens"))).toList();
                    assertThat(totals).containsExactly("8", enabled ? "18" : "26");
                    System.out.println("BOOT_USAGE enabled=" + enabled + " rounds=" + totals + " calls=2 tool=1 application=26");
                });
        } finally {
            server.stop(0);
        }
    }
}
