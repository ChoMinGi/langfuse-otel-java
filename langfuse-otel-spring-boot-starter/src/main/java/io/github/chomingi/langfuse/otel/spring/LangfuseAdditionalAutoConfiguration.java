package io.github.chomingi.langfuse.otel.spring;

import io.github.chomingi.langfuse.otel.spring.export.LangchainConfiguration;
import io.github.chomingi.langfuse.otel.spring.export.LangfuseExportConfiguration;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Configuration;

/** Opt-in Boot 3 export from the existing host tracing pipeline. */
@AutoConfiguration(afterName = "org.springframework.boot.actuate.autoconfigure.tracing.OpenTelemetryTracingAutoConfiguration")
@ConditionalOnProperty(prefix = "langfuse", name = "enabled", havingValue = "true", matchIfMissing = true)
public class LangfuseAdditionalAutoConfiguration {
    /** Creates the Boot 3 additional export configuration. */
    public LangfuseAdditionalAutoConfiguration() {}

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(prefix = "langfuse", name = "otel-mode", havingValue = "additional")
    @Import({LangfuseExportConfiguration.class, LangchainConfiguration.class})
    static class AdditionalConfiguration {}
}
