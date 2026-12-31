package io.github.chomingi.langfuse.otel.spring.export;

import io.github.chomingi.langfuse.otel.LangfuseOtel;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.ReadWriteSpan;
import io.opentelemetry.sdk.trace.ReadableSpan;
import io.opentelemetry.sdk.trace.SpanProcessor;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.util.StringUtils;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Locale;

/**
 * Installs a filtered second destination on the Boot-managed provider.
 * Imported by the generation-specific starters only when this mode is active.
 */
@Configuration(proxyBeanMethods = false)
public class LangfuseExportConfiguration {
    private static final System.Logger LOG = System.getLogger(LangfuseExportConfiguration.class.getName());

    /** Creates the dedicated export configuration. */
    public LangfuseExportConfiguration() {}

    /**
     * Applies the common transport properties to the Core builder.
     *
     * @param env application environment
     * @return builder with Langfuse connection settings
     */
    public static LangfuseOtel.Builder clientBuilder(Environment env) {
        var builder = LangfuseOtel.builder()
                .publicKey(env.getProperty("langfuse.public-key"))
                .projectId(env.getProperty("langfuse.project-id"))
                .secretKey(env.getProperty("langfuse.secret-key"))
                .allowInsecureHttpForDevelopment(env.getProperty(
                        "langfuse.allow-insecure-http-for-development", Boolean.class, false));
        String host = env.getProperty("langfuse.host");
        if (host != null) builder.host(host.strip());
        return builder;
    }

    static void checkDestination(Environment env, String endpoint) {
        String destination = route(endpoint);
        for (String key : List.of("management.otlp.tracing.endpoint",
                "management.opentelemetry.tracing.export.otlp.endpoint", "otel.exporter.otlp.traces.endpoint",
                "management.opentelemetry.export.otlp.endpoint", "otel.exporter.otlp.endpoint")) {
            String value = env.getProperty(key);
            if (!StringUtils.hasText(value)) continue;
            String hostRoute = route(value);
            if (destination.equals(hostRoute) || (key.endsWith(".otlp.endpoint")
                    && destination.equals(hostRoute + "/v1/traces"))) {
                throw new IllegalStateException("Duplicate direct OTLP destination. Use langfuse.otel-mode=external");
            }
        }
    }

    private static String route(String url) {
        URI uri;
        try {
            uri = URI.create(url.strip()).normalize();
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid OTLP endpoint");
        }
        if (uri.getHost() == null || uri.getScheme() == null) return "";
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        int port = uri.getPort() < 0 ? ("https".equals(scheme) ? 443 : 80) : uri.getPort();
        return scheme + "://" + uri.getHost().toLowerCase(Locale.ROOT) + ":" + port
                + uri.getPath().replaceFirst("/+$", "");
    }

    // A BatchSpanProcessor bean would suppress Boot's own processor. The host SDK
    // owns flush and shutdown. Never register our exporter in Boot's exporter list.
    @Bean(destroyMethod = "")
    SideProcessor langfuseDedicatedProcessor(Environment env, ListableBeanFactory beans) {
        if (!beans.containsBean("otelSdkTracerProvider")) {
            throw new IllegalStateException("Langfuse additional export requires a Boot-managed otelSdkTracerProvider. "
                    + "Configure Boot OpenTelemetry tracing or select langfuse.otel-mode=standalone.");
        }
        var builder = clientBuilder(env);
        checkDestination(env, builder.otlpTracesEndpoint());
        int capacity = env.getProperty("langfuse.follow-late-parents", Boolean.class, true) ? 4096 : 0;
        if (env.getProperty("management.tracing.sampling.probability", Double.class, 0.1) < 1.0) {
            LOG.log(System.Logger.Level.INFO,
                    "Langfuse inherits the host sampler. Unsampled calls are not exported. Check management.tracing.sampling.probability.");
        }
        var allowedModels = StringUtils.commaDelimitedListToSet(
                env.getProperty("langfuse.allowed-models", ""));
        var http = builder.buildSpanExporter(Duration.ofSeconds(2));
        var filtered = new AiOnlyExporter(http, capacity, Duration.ofSeconds(60).toNanos(), System::nanoTime, allowedModels);
        return new SideProcessor(BatchSpanProcessor.builder(filtered)
                .setMaxQueueSize(2048).setMaxExportBatchSize(512)
                .setScheduleDelay(Duration.ofSeconds(5)).setExporterTimeout(Duration.ofSeconds(3)).build());
    }

    static final class SideProcessor implements SpanProcessor {
        private final BatchSpanProcessor processor;
        SideProcessor(BatchSpanProcessor processor) { this.processor = processor; }
        @Override public boolean isStartRequired() { return false; }
        @Override public void onStart(Context parent, ReadWriteSpan span) {}
        @Override public boolean isEndRequired() { return true; }
        @Override public void onEnd(ReadableSpan span) { processor.onEnd(span); }
        @Override public CompletableResultCode forceFlush() { return processor.forceFlush(); }
        @Override public CompletableResultCode shutdown() { return processor.shutdown(); }
    }
}
