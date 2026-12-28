package io.github.chomingi.langfuse.otel.spring.boot4;

import io.github.chomingi.langfuse.otel.LangfuseOtel;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.sdk.trace.SpanProcessor;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.junit.jupiter.api.Assertions.*;

class LangfuseBoot4AutoConfigurationTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(LangfuseBoot4AutoConfiguration.class));

    @Test void disabledDoesNotNeedTracingInfrastructure() {
        runner.withPropertyValues("langfuse.enabled=false", "langfuse.otel-mode=additional")
                .run(ctx -> {
                    assertNull(ctx.getStartupFailure());
                    assertTrue(ctx.getBeansOfType(LangfuseOtel.class).isEmpty());
                    assertTrue(ctx.getBeansOfType(SpanProcessor.class).isEmpty());
                });
    }

    @Test void invalidModeAndMissingProviderFailClearly() {
        runner.withPropertyValues("langfuse.otel-mode=unknown")
                .run(ctx -> assertNotNull(ctx.getStartupFailure()));
        runner.withPropertyValues("langfuse.otel-mode=external")
                .run(ctx -> assertNotNull(ctx.getStartupFailure()));
        runner.withBean(OpenTelemetry.class, OpenTelemetry::noop)
                .withPropertyValues("langfuse.secret-key=local", "langfuse.project-id=project")
                .run(ctx -> assertNotNull(ctx.getStartupFailure()));
    }

    @Test void externalAndUnconfiguredAutoDoNotInstallExporters() {
        var host = runner.withBean(OpenTelemetry.class, OpenTelemetry::noop);
        for (var configured : java.util.List.of(host, host.withPropertyValues("langfuse.otel-mode=EXTERNAL",
                "langfuse.secret-key=s", "langfuse.public-key=p"))) {
            configured.run(ctx -> {
                assertNull(ctx.getStartupFailure());
                assertEquals(LangfuseOtel.OpenTelemetryOwnership.EXTERNAL,
                        ctx.getBean(LangfuseOtel.class).getOpenTelemetryOwnership());
                assertTrue(ctx.getBeansOfType(SpanProcessor.class).isEmpty());
                assertTrue(ctx.getBeansOfType(StandaloneObservationHandler.class).isEmpty());
            });
        }
    }

    @Test void standaloneWorksWithNoHostSdkOrModelDependency() {
        runner.withPropertyValues("langfuse.otel-mode=standalone", "langfuse.service-name=test-app",
                "langfuse.public-key=p", "langfuse.secret-key=s", "langfuse.host=https://test.invalid")
                .run(ctx -> {
                    assertNull(ctx.getStartupFailure());
                    assertTrue(ctx.getBean(LangfuseOtel.class).ownsOpenTelemetry());
                    assertNotNull(ctx.getBean(StandaloneObservationHandler.class));
                    assertTrue(ctx.getBeansOfType(SpanProcessor.class).isEmpty());
                });
    }
}
