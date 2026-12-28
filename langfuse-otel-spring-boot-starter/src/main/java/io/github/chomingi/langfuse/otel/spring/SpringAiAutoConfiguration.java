package io.github.chomingi.langfuse.otel.spring;

import io.github.chomingi.langfuse.otel.LangfuseOtel;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Role;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;

/**
 * Adds Langfuse tracing decorators to supported Spring AI model beans.
 */
@Conditional(LegacyInstrumentationCondition.class)
@AutoConfiguration(after = LangfuseOtelCoreAutoConfiguration.class)
@ConditionalOnClass(name = "org.springframework.ai.chat.model.ChatModel")
@ConditionalOnProperty(prefix = "langfuse", name = "enabled", havingValue = "true", matchIfMissing = true)
@ConditionalOnBean(LangfuseOtel.class)
@Import(SpringAiNativeObservationConfiguration.class)
public class SpringAiAutoConfiguration {

    /** Creates the configuration for Spring AI model instrumentation. */
    public SpringAiAutoConfiguration() {}

    private enum InstrumentationMode { DECORATOR, NATIVE }

    @Bean
    static InitializingBean validateSpringAiInstrumentationMode(Environment environment) {
        return () -> {
            String mode = environment.getProperty("langfuse.spring-ai.instrumentation", "decorator");
            for (InstrumentationMode supported : InstrumentationMode.values()) {
                if (supported.name().equalsIgnoreCase(mode)) {
                    return;
                }
            }
            throw new IllegalStateException(
                    "langfuse.spring-ai.instrumentation must be 'decorator' or 'native'");
        };
    }

    /**
     * Creates infrastructure that decorates Spring AI chat models.
     *
     * @param langfuseOtelProvider provider for the tracing integration
     * @return the chat model post-processor
     */
    @Bean
    @Role(BeanDefinition.ROLE_INFRASTRUCTURE)
    @ConditionalOnProperty(prefix = "langfuse.spring-ai", name = "instrumentation",
            havingValue = "decorator", matchIfMissing = true)
    public static SpringAiChatModelBeanPostProcessor springAiChatModelBeanPostProcessor(ObjectProvider<LangfuseOtel> langfuseOtelProvider) {
        return new SpringAiChatModelBeanPostProcessor(langfuseOtelProvider);
    }

    /**
     * Creates infrastructure that decorates Spring AI embedding models.
     *
     * @param langfuseOtelProvider provider for the tracing integration
     * @return the embedding model post-processor
     */
    @Bean
    @Role(BeanDefinition.ROLE_INFRASTRUCTURE)
    @ConditionalOnProperty(prefix = "langfuse.spring-ai", name = "instrumentation",
            havingValue = "decorator", matchIfMissing = true)
    public static SpringAiEmbeddingModelBeanPostProcessor springAiEmbeddingModelBeanPostProcessor(ObjectProvider<LangfuseOtel> langfuseOtelProvider) {
        return new SpringAiEmbeddingModelBeanPostProcessor(langfuseOtelProvider);
    }

    /**
     * Creates infrastructure that decorates Spring AI image models.
     *
     * @param langfuseOtelProvider provider for the tracing integration
     * @return the image model post-processor
     */
    @Bean
    @Role(BeanDefinition.ROLE_INFRASTRUCTURE)
    @ConditionalOnProperty(prefix = "langfuse.spring-ai", name = "instrumentation",
            havingValue = "decorator", matchIfMissing = true)
    public static SpringAiImageModelBeanPostProcessor springAiImageModelBeanPostProcessor(ObjectProvider<LangfuseOtel> langfuseOtelProvider) {
        return new SpringAiImageModelBeanPostProcessor(langfuseOtelProvider);
    }
}
