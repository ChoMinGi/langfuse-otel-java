package io.github.chomingi.langfuse.otel.spring.export;

import dev.langchain4j.observation.listener.ObservationChatModelListener;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.SpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.mock.env.MockEnvironment;

import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class LangfuseExportConfigurationTest {
    private static final String URL = "https://test.invalid/tenant/api/public/otel/v1/traces";

    @Test void normalizesDirectAndBaseOtlpDestinationsAcrossBootVersions() {
        for (String key : List.of("management.otlp.tracing.endpoint",
                "management.opentelemetry.tracing.export.otlp.endpoint", "otel.exporter.otlp.traces.endpoint")) {
            var env = new MockEnvironment().withProperty(key,
                    "https://TEST.invalid:443/tenant/./api/public/otel/v1/traces/?token=sensitive");
            var error = assertThrows(IllegalStateException.class,
                    () -> LangfuseExportConfiguration.checkDestination(env, URL));
            assertFalse(error.getMessage().contains("sensitive"));
            assertDoesNotThrow(() -> LangfuseExportConfiguration.checkDestination(env,
                    URL.replace("tenant", "different")));
        }
        for (String key : List.of("otel.exporter.otlp.endpoint", "management.opentelemetry.export.otlp.endpoint")) {
            var env = new MockEnvironment().withProperty(key, "https://test.invalid/tenant/api/public/otel/");
            assertThrows(IllegalStateException.class, () -> LangfuseExportConfiguration.checkDestination(env, URL));
        }
    }

    @Test void invalidDestinationDoesNotExposeTheUrl() {
        var env = new MockEnvironment().withProperty("management.otlp.tracing.endpoint", "bad url?key=sensitive");
        var error = assertThrows(IllegalArgumentException.class,
                () -> LangfuseExportConfiguration.checkDestination(env, URL));
        assertFalse(error.getMessage().contains("sensitive"));
        assertNull(error.getCause());
    }

    @Test void missingBootProviderIsAnActionableConfigurationError() {
        var failure = assertThrows(IllegalStateException.class, () -> new LangfuseExportConfiguration()
                .langfuseDedicatedProcessor(new MockEnvironment(), new DefaultListableBeanFactory()));
        assertTrue(failure.getMessage().contains("standalone"));
    }

    @Test void processorIsPrivateToTheSdkAndCanFlushAndStop() {
        var env = new MockEnvironment().withProperty("langfuse.host", "https://test.invalid/tenant/")
                .withProperty("langfuse.project-id", "pr-local").withProperty("langfuse.secret-key", "local")
                .withProperty("langfuse.follow-late-parents", "false");
        assertEquals(URL, LangfuseExportConfiguration.clientBuilder(env).otlpTracesEndpoint());
        var beans = new DefaultListableBeanFactory();
        try (var provider = SdkTracerProvider.builder().build()) {
            beans.registerSingleton("otelSdkTracerProvider", provider);
            var processor = new LangfuseExportConfiguration().langfuseDedicatedProcessor(env, beans);
            try {
                assertFalse(processor.isStartRequired());
                assertTrue(processor.isEndRequired());
                assertTrue(processor.forceFlush().join(5, TimeUnit.SECONDS).isSuccess());
            } finally {
                assertTrue(processor.shutdown().join(5, TimeUnit.SECONDS).isSuccess());
            }
        }
    }

    @Test void noLangfuseExporterBeanCanBePickedUpByBootsDefaultProcessor() {
        new ApplicationContextRunner().withUserConfiguration(LangfuseExportConfiguration.class)
                .withBean("otelSdkTracerProvider", SdkTracerProvider.class, () -> SdkTracerProvider.builder().build())
                .withPropertyValues("langfuse.public-key=public", "langfuse.secret-key=secret",
                        "management.tracing.sampling.probability=1.0")
                .run(ctx -> {
                    assertNull(ctx.getStartupFailure());
                    assertTrue(ctx.getBeansOfType(SpanExporter.class).isEmpty());
                    var processor = ctx.getBean(SpanProcessor.class);
                    try (var provider = SdkTracerProvider.builder().addSpanProcessor(processor).build()) {
                        provider.get("host").spanBuilder("unrelated").setParent(Context.root()).startSpan().end();
                        assertTrue(provider.forceFlush().join(5, TimeUnit.SECONDS).isSuccess());
                    }
                });
    }

    @Test void langchainListenerBacksOffWhenApplicationAlreadySuppliesOne() {
        var runner = new ApplicationContextRunner().withUserConfiguration(LangchainConfiguration.class)
                .withBean(ObservationRegistry.class, ObservationRegistry::create)
                .withBean(SimpleMeterRegistry.class, SimpleMeterRegistry::new);
        runner.run(ctx -> assertEquals(1, ctx.getBeansOfType(ObservationChatModelListener.class).size()));
        var meterRegistry = new SimpleMeterRegistry();
        try {
            var existing = new ObservationChatModelListener(ObservationRegistry.create(), meterRegistry);
            runner.withBean(ObservationChatModelListener.class, () -> existing)
                    .run(ctx -> assertSame(existing, ctx.getBean(ObservationChatModelListener.class)));
        } finally {
            meterRegistry.close();
        }
    }
}
