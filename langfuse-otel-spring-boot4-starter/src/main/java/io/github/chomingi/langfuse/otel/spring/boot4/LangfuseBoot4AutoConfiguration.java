package io.github.chomingi.langfuse.otel.spring.boot4;

import io.github.chomingi.langfuse.otel.LangfuseOtel;
import io.github.chomingi.langfuse.otel.spring.export.LangchainConfiguration;
import io.github.chomingi.langfuse.otel.spring.export.LangfuseExportConfiguration;
import io.opentelemetry.api.OpenTelemetry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.util.StringUtils;

import java.util.Locale;

/** Boot 4 native observation integration. No Spring AI or LangChain4j types are required. */
@AutoConfiguration(afterName = "org.springframework.boot.micrometer.tracing.opentelemetry.autoconfigure.OpenTelemetryTracingAutoConfiguration")
@ConditionalOnProperty(prefix = "langfuse", name = "enabled", havingValue = "true", matchIfMissing = true)
@Import({StandaloneConfiguration.class, LangchainConfiguration.class})
public class LangfuseBoot4AutoConfiguration {
    /** Creates the Boot 4 configuration. */
    public LangfuseBoot4AutoConfiguration() {}

    private static String mode(Environment env) {
        String requested = env.getProperty("langfuse.otel-mode", "auto").toLowerCase(Locale.ROOT);
        return switch (requested) {
            case "standalone", "additional", "external" -> requested;
            case "auto" -> StringUtils.hasText(env.getProperty("langfuse.secret-key"))
                    && (StringUtils.hasText(env.getProperty("langfuse.public-key"))
                    || StringUtils.hasText(env.getProperty("langfuse.project-id"))) ? "additional" : "external";
            default -> throw new IllegalArgumentException("Invalid langfuse.otel-mode");
        };
    }

    @Configuration(proxyBeanMethods = false)
    @Conditional(AdditionalMode.class)
    @Import(LangfuseExportConfiguration.class)
    static class AdditionalConfiguration {}

    static final class AdditionalMode implements Condition {
        @Override public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return "additional".equals(mode(context.getEnvironment()));
        }
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(LangfuseOtel.class)
    LangfuseOtel langfuseOtel(Environment env, ObjectProvider<OpenTelemetry> telemetry) {
        if ("standalone".equals(mode(env))) {
            var builder = LangfuseExportConfiguration.clientBuilder(env)
                    .environment(env.getProperty("langfuse.environment"))
                    .release(env.getProperty("langfuse.release"));
            String service = env.getProperty("langfuse.service-name");
            if (StringUtils.hasText(service)) builder.serviceName(service);
            return builder.build();
        }
        OpenTelemetry host = telemetry.getIfUnique();
        if (host == null) {
            throw new IllegalStateException("Expected an unambiguous OpenTelemetry bean. "
                    + "Enable Boot tracing or select langfuse.otel-mode=standalone.");
        }
        return LangfuseOtel.externalBuilder(host).build();
    }
}
