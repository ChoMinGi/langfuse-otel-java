package io.github.chomingi.langfuse.otel.spring;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;

/** Additional mode consumes the host's native spans and must not also decorate models. */
final class LegacyInstrumentationCondition implements Condition {
    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        return !"additional".equalsIgnoreCase(context.getEnvironment().getProperty("langfuse.otel-mode"));
    }
}
