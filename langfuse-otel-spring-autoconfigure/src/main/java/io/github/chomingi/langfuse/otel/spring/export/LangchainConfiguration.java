package io.github.chomingi.langfuse.otel.spring.export;

import dev.langchain4j.observation.listener.ObservationChatModelListener;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Optional integration. The provider's Spring starter attaches listener beans to its models. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnClass(name = {"dev.langchain4j.observation.listener.ObservationChatModelListener",
        "io.micrometer.core.instrument.MeterRegistry"})
public class LangchainConfiguration {

    /** Configuration for the optional LangChain4j observation module. */
    public LangchainConfiguration() {}

    @Bean
    @ConditionalOnMissingBean(ObservationChatModelListener.class)
    ObservationChatModelListener langfuseObservationChatModelListener(
            ObservationRegistry observations, MeterRegistry meters) {
        return new ObservationChatModelListener(observations, meters);
    }
}
