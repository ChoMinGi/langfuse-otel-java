package io.github.chomingi.langfuse.otel.spring.boot4;

import io.github.chomingi.langfuse.otel.LangfuseOtel;
import io.micrometer.observation.Observation;
import io.opentelemetry.api.OpenTelemetry;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StandaloneConfigurationTest {

    private final ApplicationContextRunner runner =
            new ApplicationContextRunner().withUserConfiguration(StandaloneConfiguration.class);

    @Test
    void neverInstallsInHostModesOrByDefault() {
        runner.run(context -> assertTrue(context.getBeansOfType(StandaloneObservationHandler.class).isEmpty()));
        for (String mode : new String[]{"auto", "external"}) {
            runner.withPropertyValues("langfuse.otel-mode=" + mode)
                    .run(context -> assertTrue(context.getBeansOfType(StandaloneObservationHandler.class).isEmpty()));
        }
    }

    @Test
    void capturesOnlyWithAnOwnedSdk() {
        var observation = new Observation.Context();
        observation.setName("gen_ai.client.operation");
        var standalone = runner.withPropertyValues("langfuse.otel-mode=standalone");
        standalone.withBean(LangfuseOtel.class, () -> LangfuseOtel.externalBuilder(OpenTelemetry.noop()).build())
                .run(context -> assertFalse(context.getBean(StandaloneObservationHandler.class).supportsContext(observation)));
        standalone.withBean(LangfuseOtel.class, () -> LangfuseOtel.builder()
                        .host("https://localhost").publicKey("pk-test").secretKey("sk-test").build())
                .run(context -> assertTrue(context.getBean(StandaloneObservationHandler.class).supportsContext(observation)));
    }
}
