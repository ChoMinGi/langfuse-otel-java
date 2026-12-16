package io.github.chomingi.langfuse.otel.spring;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.TokenUsage;
import io.github.chomingi.langfuse.otel.LangfuseAttributes;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;

import java.util.List;
import java.util.stream.Collectors;

final class LangChain4jTelemetry {

    private static final String OPEN_AI_USAGE = "dev.langchain4j.model.openai.OpenAiTokenUsage";
    private static final AttributeKey<List<String>> FINISH = AttributeKey.stringArrayKey("gen_ai.response.finish_reasons");

    private LangChain4jTelemetry() {}

    static String safeText(ChatMessage message) {
        if (message instanceof UserMessage user) {
            return user.contents().stream().filter(TextContent.class::isInstance)
                    .map(TextContent.class::cast).map(TextContent::text).collect(Collectors.joining("\n"));
        }
        if (message instanceof SystemMessage system) {
            return system.text();
        }
        if (message instanceof AiMessage assistant) {
            return assistant.text();
        }
        if (message instanceof ToolExecutionResultMessage tool) {
            try {
                return tool.text();
            } catch (IllegalArgumentException | IllegalStateException unsupportedContent) {
                return null;
            }
        }
        return null;
    }

    static void recordResponse(Span span, ChatResponse response) {
        var reason = response.finishReason();
        if (reason != null) {
            span.setAttribute(FINISH, List.of(reason.name()));
        }
        TokenUsage usage = response.tokenUsage();
        if (usage == null || !OPEN_AI_USAGE.equals(usage.getClass().getName())) {
            return;
        }
        try {
            String details = Codec.encode(usage);
            if (details != null) {
                span.setAttribute(LangfuseAttributes.OBSERVATION_USAGE_DETAILS, details);
            }
        } catch (LinkageError unsupportedProviderVersion) {
            // Unsupported optional module versions keep the existing aggregate path.
        }
    }

    private static final class Codec {

        private Codec() {}

        static String encode(TokenUsage usage) {
            var nativeUsage = (dev.langchain4j.model.openai.OpenAiTokenUsage) usage;
            var input = nativeUsage.inputTokensDetails();
            var output = nativeUsage.outputTokensDetails();
            if (input == null && output == null) {
                return null;
            }
            return ModelUsageDetails.encode(usage.inputTokenCount(), usage.outputTokenCount(),
                    usage.totalTokenCount(), input == null ? null : input.cachedTokens(),
                    output == null ? null : output.reasoningTokens());
        }
    }
}
