package io.github.chomingi.langfuse.otel.spring;

import io.github.chomingi.langfuse.otel.LangfuseOtel;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionOutcome;
import org.springframework.boot.autoconfigure.condition.SpringBootCondition;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.type.AnnotatedTypeMetadata;

/** Adds optional Actuator and Micrometer signals for the Langfuse OTel runtime. */
@AutoConfiguration(after = LangfuseOtelCoreAutoConfiguration.class)
@ConditionalOnProperty(prefix = "langfuse", name = "enabled", havingValue = "true", matchIfMissing = true)
public class LangfuseOtelObservabilityAutoConfiguration {

    /** Creates the configuration for runtime health and metrics. */
    public LangfuseOtelObservabilityAutoConfiguration() {}

    // Boot 3 converts the individual setting to Boolean, but treats only "true"
    // as enabled for an explicitly configured global default.
    static final class HealthEnabled extends SpringBootCondition {
        @Override
        public ConditionOutcome getMatchOutcome(ConditionContext context, AnnotatedTypeMetadata metadata) {
            var environment = context.getEnvironment();
            String key = "management.health.langfuse.enabled";
            if (environment.containsProperty(key)) {
                return new ConditionOutcome(environment.getProperty(key, Boolean.class, true), key);
            }
            String defaults = "management.health.defaults.enabled";
            return new ConditionOutcome(Boolean.parseBoolean(environment.getProperty(defaults, "true")), defaults);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(value = HealthIndicator.class,
            name = "org.springframework.boot.actuate.autoconfigure.health.ConditionalOnEnabledHealthIndicator")
    @ConditionalOnBean(LangfuseOtel.class)
    static class HealthConfiguration {

        @Bean
        @Conditional(HealthEnabled.class)
        @ConditionalOnMissingBean(name = "langfuseHealthIndicator")
        HealthIndicator langfuseHealthIndicator(LangfuseOtel langfuseOtel) {
            return new LangfuseOtelHealthIndicator(langfuseOtel);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(MeterBinder.class)
    @ConditionalOnBean(LangfuseOtel.class)
    static class MetricsConfiguration {

        @Bean
        @ConditionalOnMissingBean(name = "langfuseOtelMeterBinder")
        MeterBinder langfuseOtelMeterBinder(LangfuseOtel langfuseOtel) {
            return new LangfuseOtelMeterBinder(langfuseOtel);
        }
    }
}
