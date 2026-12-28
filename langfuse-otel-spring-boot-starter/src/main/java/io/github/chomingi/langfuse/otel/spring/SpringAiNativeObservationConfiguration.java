package io.github.chomingi.langfuse.otel.spring;

import io.github.chomingi.langfuse.otel.LangfuseOtel;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.handler.TracingObservationHandler;
import io.micrometer.tracing.otel.bridge.OtelTracer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;

import java.util.List;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "langfuse.spring-ai", name = "instrumentation", havingValue = "native")
@Import({SpringAiNativeRagConfiguration.VectorStoreConfiguration.class,
        SpringAiNativeRagConfiguration.ChatClientConfiguration.class, SpringAiOpenAiUsageConfiguration.class})
class SpringAiNativeObservationConfiguration {

    @Bean
    SmartInitializingSingleton verifyLangfuseNativeObservationRegistry(
            ObjectProvider<ObservationRegistry> registries) {
        return () -> {
            ObservationRegistry registry = registries.getIfUnique();
            if (registry == null || registry.isNoop()) {
                throw new IllegalStateException("Native Spring AI instrumentation requires an active Boot "
                        + "ObservationRegistry; use decorator mode to instrument without native observations");
            }
        };
    }

    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE)
    TracingObservationHandler<Observation.Context> langfuseSpringAiObservationHandler(
            LangfuseOtel langfuseOtel, Tracer tracer, Environment environment) {
        if (!(tracer instanceof OtelTracer)
                || langfuseOtel.getOpenTelemetryOwnership() != LangfuseOtel.OpenTelemetryOwnership.EXTERNAL) {
            throw new IllegalStateException("Native Spring AI instrumentation requires the existing application "
                    + "OpenTelemetry SDK and Micrometer OTel tracing bridge");
        }
        for (String key : List.of("management.tracing.enabled",
                "management.observations.enable.all", "management.observations.enable.gen_ai",
                "management.observations.enable.gen_ai.client.operation")) {
            if (!environment.getProperty(key, Boolean.class, true)) {
                throw new IllegalStateException("Native Spring AI instrumentation requires " + key
                        + " to be enabled; use decorator mode to instrument without native observations");
            }
        }
        // These switches use separate framework handlers and can bypass the Langfuse capture policy.
        for (String key : List.of("spring.ai.chat.observations.log-prompt",
                "spring.ai.chat.client.observations.log-prompt", "spring.ai.chat.client.observations.include-input",
                "spring.ai.chat.client.observations.include-prompt", "spring.ai.chat.observations.include-prompt",
                "spring.ai.chat.observations.include-completion",
                "spring.ai.chat.observations.log-completion", "spring.ai.chat.observations.include-error-logging",
                "spring.ai.image.observations.log-prompt", "spring.ai.image.observations.include-prompt", "spring.ai.embedding.observations.log-input",
                "spring.ai.tools.observations.include-content", "spring.ai.tools.observations.log-arguments",
                "spring.ai.tools.observations.log-result",
                "spring.ai.vectorstore.observations.log-query-response")) {
            if (environment.getProperty(key, Boolean.class, false)) {
                throw new IllegalStateException("Disable " + key
                        + " in native mode; configure Langfuse capture policies instead");
            }
        }
        return new SpringAiNativeObservationHandler(tracer, langfuseOtel,
                environment.getProperty("langfuse.spring-ai.structured-content", Boolean.class, false),
                environment.getProperty("langfuse.spring-ai.usage-validation", Boolean.class, false));
    }
}
