package probe;

import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.beans.factory.support.BeanDefinitionOverrideException;

import static org.junit.jupiter.api.Assertions.*;

class CollisionTest {
    @SpringBootConfiguration @EnableAutoConfiguration static class BareHost {}

    @Test void twoVendorStartersCollideWithoutAnyLangfuseCode() {
        assertThrows(ClassNotFoundException.class, () -> Class.forName("io.github.chomingi.langfuse.otel.LangfuseOtel"));
        var failure = assertThrows(BeanDefinitionOverrideException.class, () -> {
            try (var unused = new SpringApplicationBuilder(BareHost.class).web(WebApplicationType.NONE).run(
                    "--spring.config.name=dual-local-fixture", "--spring.main.banner-mode=off",
                    "--spring.ai.openai.api-key=fixture-only", "--langchain4j.open-ai.chat-model.api-key=fixture-only",
                    "--spring.ai.openai.base-url=http://127.0.0.1:1", "--langchain4j.open-ai.chat-model.base-url=http://127.0.0.1:1")) {
                fail("unexpected successful startup");
            }
        });
        assertEquals("openAiChatModel", failure.getBeanName());
        assertTrue(failure.getMessage().contains("dev/langchain4j"));
        assertTrue(failure.getMessage().contains("org/springframework/ai"));
        System.out.println("CONTROL noStarter=true collision=" + failure.getBeanName());
    }
}
