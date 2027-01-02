package io.github.chomingi.langfuse.otel.spring;

import io.github.chomingi.langfuse.otel.LangfuseOtel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.SpringBootVersion;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.SpringVersion;

import static org.assertj.core.api.Assertions.assertThat;

class Boot3HealthConditionCompatibilityTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    LangfuseOtelCoreAutoConfiguration.class,
                    LangfuseOtelObservabilityAutoConfiguration.class))
            .withPropertyValues("langfuse.public-key=pk-test", "langfuse.secret-key=sk-test");

    @Test
    void exercisesTheBoot3HostAtRuntime() {
        assertThat(SpringBootVersion.getVersion()).startsWith("3.");
        assertThat(SpringVersion.getVersion()).startsWith("6.");
    }

    // Boot 3 converts the per-indicator property to Boolean but parses the global
    // default as a string. An explicitly empty override differs from a missing one.
    @ParameterizedTest(name = "defaults={0}, langfuse={1} -> enabled={2}")
    @CsvSource({
            "false, true, true",
            "true, false, false",
            "false, on, true",
            "false, '', true",
            "on, , false",
            "'', , false",
            "invalid, , false",
            "TRUE, , true"
    })
    void matchesBoot3HealthPropertyPrecedence(String defaults, String langfuse, boolean expected) {
        ApplicationContextRunner configured = runner.withPropertyValues(
                "management.health.defaults.enabled=" + defaults);
        if (langfuse != null) {
            configured = configured.withPropertyValues("management.health.langfuse.enabled=" + langfuse);
        }
        configured.run(context -> {
            assertThat(context).hasNotFailed().hasBean("langfuseOtelMeterBinder");
            assertThat(context.containsBean("langfuseHealthIndicator")).isEqualTo(expected);
        });
    }

    @Test
    void invalidIndicatorOverrideFailsEvenWithDisabledDefaults() {
        runner.withPropertyValues(
                        "management.health.defaults.enabled=false",
                        "management.health.langfuse.enabled=invalid")
                .run(context -> assertThat(context).hasFailed()
                        .getFailure().hasRootCauseInstanceOf(IllegalArgumentException.class));
    }

    @Test
    void actuatorApiAloneDoesNotActivateHealthWithoutActuatorAutoConfiguration() {
        runner.withClassLoader(new FilteredClassLoader("org.springframework.boot.actuate.autoconfigure.health"))
                .run(context -> {
                    assertThat(context).hasSingleBean(LangfuseOtel.class);
                    assertThat(context).doesNotHaveBean("langfuseHealthIndicator");
                    assertThat(context).hasBean("langfuseOtelMeterBinder");
                });
    }
}
