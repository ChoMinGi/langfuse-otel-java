package io.github.chomingi.langfuse.otel.spring;

import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Role;

@Configuration(proxyBeanMethods = false)
@ConditionalOnClass(name = {"org.springframework.ai.openai.api.OpenAiApi",
        "org.springframework.web.reactive.function.client.WebClient"})
@ConditionalOnProperty(prefix = "langfuse.spring-ai", name = "usage-validation", havingValue = "true")
class SpringAiOpenAiUsageConfiguration {
    @Bean
    @Role(BeanDefinition.ROLE_INFRASTRUCTURE)
    static BeanPostProcessor langfuseOpenAiUsageProcessor(ObjectProvider<ObservationRegistry> registries) {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String name) {
                if (!(bean instanceof OpenAiApi api)) return bean;
                try {
                    return SpringAiOpenAiObservability.wrap(api, registries::getIfUnique);
                } catch (RuntimeException failure) {
                    // Keep the original client. Its observation will report unverified usage.
                    return bean;
                }
            }
        };
    }
}
