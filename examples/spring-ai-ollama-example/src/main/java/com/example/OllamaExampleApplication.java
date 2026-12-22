package com.example;

import io.github.chomingi.langfuse.otel.LangfuseOtel;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;

@SpringBootApplication
public class OllamaExampleApplication {

    public static void main(String[] args) {
        SpringApplication.run(OllamaExampleApplication.class, args).close();
    }

    @Bean
    CommandLineRunner run(ChatModel chatModel, LangfuseOtel langfuseOtel) {
        return args -> {
            String question = args.length > 0 ? String.join(" ", args) : "What is the capital of South Korea?";
            ChatResponse response = chatModel.call(new Prompt(question));
            System.out.println("Answer: " + response.getResult().getOutput().getText());
            System.out.println("Model: " + response.getMetadata().getModel());
            System.out.println("Tokens: " + response.getMetadata().getUsage().getTotalTokens());
            langfuseOtel.flush();
            if (langfuseOtel.isNoop()) {
                System.out.println("Langfuse tracing is a no-op, so no trace was sent. "
                        + "Check your Langfuse configuration.");
            } else {
                System.out.println("Done. Open your Langfuse project and look for one generation for this call.");
            }
        };
    }
}
