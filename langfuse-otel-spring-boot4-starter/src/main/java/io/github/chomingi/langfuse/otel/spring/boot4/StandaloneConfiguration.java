package io.github.chomingi.langfuse.otel.spring.boot4;

import io.github.chomingi.langfuse.otel.LangfuseOtel;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.util.StringUtils;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "langfuse", name = "otel-mode", havingValue = "standalone")
class StandaloneConfiguration {

    @Bean
    StandaloneObservationHandler langfuseStandaloneObservationHandler(LangfuseOtel client, Environment environment) {
        var allowedModels = StringUtils.commaDelimitedListToSet(environment.getProperty("langfuse.allowed-models", ""));
        return new StandaloneObservationHandler(client.ownsOpenTelemetry() ? client.getTracer() : null, allowedModels);
    }
}
