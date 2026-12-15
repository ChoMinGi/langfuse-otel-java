package io.github.chomingi.langfuse.otel.spring;

import io.github.chomingi.langfuse.otel.ContentCaptureType;
import io.github.chomingi.langfuse.otel.LangfuseAttributes;
import io.github.chomingi.langfuse.otel.LangfuseContext;
import io.github.chomingi.langfuse.otel.LangfuseOtel;
import io.micrometer.observation.Observation;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.handler.DefaultTracingObservationHandler;
import io.micrometer.tracing.otel.bridge.OtelSpan;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Context;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import io.opentelemetry.api.common.AttributeKey;
import org.springframework.ai.chat.metadata.EmptyUsage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.embedding.observation.EmbeddingModelObservationContext;
import org.springframework.ai.image.observation.ImageModelObservationContext;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;
import org.springframework.ai.model.tool.ToolCallingChatOptions;

import java.util.LinkedHashSet;
import java.util.List;

/** Boot selects this instead of its generic tracing handler for supported Spring AI observations. */
final class SpringAiNativeObservationHandler extends DefaultTracingObservationHandler {

    private static final String[] RAW_CONTENT_KEYS = {
        "gen_ai.prompt", "gen_ai.completion", "gen_ai.input.messages", "gen_ai.output.messages",
        "gen_ai.system_instructions", "gen_ai.tool.call.arguments", "gen_ai.tool.call.result",
        "gen_ai.request.stop_sequences", "gen_ai.response.id", "gen_ai.response.finish_reasons",
        "spring.ai.tool.call.arguments", "spring.ai.tool.call.result",
        "spring.ai.tool.definition.description", "spring.ai.tool.definition.schema",
        LangfuseAttributes.OBSERVATION_INPUT, LangfuseAttributes.OBSERVATION_OUTPUT,
        LangfuseAttributes.TRACE_INPUT, LangfuseAttributes.TRACE_OUTPUT,
        LangfuseAttributes.OBSERVATION_STATUS_MESSAGE
    };

    private final LangfuseOtel langfuse;
    private final boolean structuredContent;

    SpringAiNativeObservationHandler(Tracer tracer, LangfuseOtel langfuse, boolean structuredContent) {
        super(tracer);
        this.langfuse = langfuse;
        this.structuredContent = structuredContent;
    }

    @Override
    public boolean supportsContext(Observation.Context context) {
        return context instanceof ChatModelObservationContext || context instanceof EmbeddingModelObservationContext
                || context instanceof ImageModelObservationContext || context instanceof ToolCallingObservationContext;
    }

    @Override
    public void onStart(Observation.Context context) {
        super.onStart(context);
        Span span = span(context);
        LangfuseContext.applyFrom(span, Context.current());
        span.setAttribute(LangfuseAttributes.OBSERVATION_TYPE,
                context instanceof ToolCallingObservationContext ? "tool" : "generation");
        if (context instanceof ToolCallingObservationContext tool) {
            try {
                String name = tool.getToolDefinition().name();
                if (SpringAiToolObservability.isIdentifier(name)) {
                    span.setAttribute("gen_ai.tool.name", name);
                }
            } catch (RuntimeException ignored) {
                // Tool identification cannot prevent the framework from running a tool.
            }
        }
    }

    @Override
    public void onError(Observation.Context context) {
        // Micrometer's default records the raw throwable (message and stack); use our existing policy.
        langfuse.recordException(span(context), context.getError());
    }

    @Override
    public void onStop(Observation.Context context) {
        try {
            context.removeHighCardinalityKeyValues(RAW_CONTENT_KEYS);
            context.removeLowCardinalityKeyValues(RAW_CONTENT_KEYS);
            Span span = span(context);
            if (context instanceof ChatModelObservationContext chat) {
                var response = chat.getResponse();
                try {
                    recordToolLinks(span, chat);
                } catch (RuntimeException ignored) {
                    // Keep legacy model telemetry if a provider supplies incomplete tool metadata.
                }
                if (response != null) {
                    var reasons = response.getResults().stream().map(g -> g.getMetadata().getFinishReason())
                            .filter(SpringAiStructuredMessages::knownFinishReason).toList();
                    if (!reasons.isEmpty()) {
                        span.setAttribute(AttributeKey.stringArrayKey("gen_ai.response.finish_reasons"), reasons);
                    }
                }
                var metadata = response == null ? null : response.getMetadata();
                if (metadata != null) {
                    String model = metadata.getModel();
                    if (model != null && !model.isBlank()) {
                        span.setAttribute(LangfuseAttributes.OBSERVATION_MODEL, model);
                    }
                    boolean isolatedUsage = chat.getRequest().getOptions() instanceof ToolCallingChatOptions options
                            && Boolean.FALSE.equals(options.getInternalToolExecutionEnabled());
                    recordUsage(span, chat, metadata.getUsage(), isolatedUsage);
                }
                if (langfuse.getContentCapturePolicy().isInputCaptureEnabled()) {
                    if (structuredContent) {
                        String encoded = SpringAiStructuredMessages.input(chat.getRequest().getInstructions(),
                                langfuse.getContentCapturePolicy().getMaxLength());
                        langfuse.recordValidatedContent(span, ContentCaptureType.INPUT, encoded,
                                SpringAiStructuredMessages::validInput);
                    } else {
                        langfuse.recordInput(span, chat.getRequest().getContents());
                    }
                }
                if (context.getError() == null && response != null
                        && langfuse.getContentCapturePolicy().isOutputCaptureEnabled()) {
                    if (structuredContent) {
                        String encoded = SpringAiStructuredMessages.output(response.getResults(),
                                langfuse.getContentCapturePolicy().getMaxLength());
                        langfuse.recordValidatedContent(span, ContentCaptureType.OUTPUT, encoded,
                                SpringAiStructuredMessages::validOutput);
                    } else {
                        List<String> contents = response.getResults().stream()
                                .map(g -> g.getOutput().getText()).filter(t -> t != null).toList();
                        if (!contents.isEmpty()) {
                            langfuse.recordOutput(span, contents.size() == 1 ? contents.get(0) : contents);
                        }
                    }
                }
            } else if (context instanceof ToolCallingObservationContext tool) {
                String id = SpringAiToolObservability.toolCallId(tool);
                if (id != null) {
                    span.setAttribute("gen_ai.tool.call.id", id);
                }
                langfuse.recordInput(span, tool.getToolCallArguments());
                if (context.getError() == null) {
                    langfuse.recordOutput(span, tool.getToolCallResult());
                }
            } else if (context instanceof EmbeddingModelObservationContext embedding) {
                var response = embedding.getResponse();
                var metadata = response == null ? null : response.getMetadata();
                var usage = metadata == null ? null : metadata.getUsage();
                if (usage == null || usage instanceof EmptyUsage) {
                    omitUnavailableUsage(context);
                }
                if (langfuse.getContentCapturePolicy().isInputCaptureEnabled()) {
                    langfuse.recordInput(span, embedding.getRequest().getInstructions());
                }
            } else if (context instanceof ImageModelObservationContext image
                    && langfuse.getContentCapturePolicy().isInputCaptureEnabled()) {
                langfuse.recordInput(span, image.getRequest().getInstructions().stream()
                        .map(message -> message.getText()).toList());
            }
        } catch (Throwable failure) {
            InstrumentationFailureSupport.rethrowIfFatal(failure);
        } finally {
            super.onStop(context);
        }
    }

    private static void recordToolLinks(Span span, ChatModelObservationContext chat) {
        var response = chat.getResponse();
        if (response != null) {
            var requested = response.getResults().stream().flatMap(g -> g.getOutput().getToolCalls().stream())
                    .map(ToolCall::id).filter(SpringAiToolObservability::isIdentifier).distinct().toList();
            if (!requested.isEmpty()) {
                span.setAttribute(AttributeKey.stringArrayKey("spring_ai.langfuse.tool.request.ids"), requested);
            }
        }
        var instructions = chat.getRequest().getInstructions();
        var received = new LinkedHashSet<String>();
        int start = instructions.size();
        while (start > 0 && instructions.get(start - 1) instanceof ToolResponseMessage) {
            start--;
        }
        for (var message : instructions.subList(start, instructions.size())) {
            for (var toolResponse : ((ToolResponseMessage) message).getResponses()) {
                if (SpringAiToolObservability.isIdentifier(toolResponse.id())) {
                    received.add(toolResponse.id());
                }
            }
        }
        if (!received.isEmpty()) {
            span.setAttribute(AttributeKey.stringArrayKey("spring_ai.langfuse.tool.response.ids"), List.copyOf(received));
        }
    }

    private static void recordUsage(Span span, Observation.Context context, Usage usage, boolean isolatedUsage) {
        if (usage == null || usage instanceof EmptyUsage) {
            omitUnavailableUsage(context);
            return;
        }
        var known = isolatedUsage ? SpringAiOpenAiUsage.tryEncode(usage) : null;
        String details;
        if (known == null) {
            details = ModelUsageDetails.encode(usage.getPromptTokens(), usage.getCompletionTokens(),
                    usage.getTotalTokens(), null, null);
        } else {
            // The framework may have replaced a missing raw count with zero or a derived total.
            omitUnavailable(context, LangfuseAttributes.GEN_AI_USAGE_INPUT_TOKENS, known.inputPresent());
            omitUnavailable(context, LangfuseAttributes.GEN_AI_USAGE_OUTPUT_TOKENS, known.outputPresent());
            omitUnavailable(context, LangfuseAttributes.GEN_AI_USAGE_TOTAL_TOKENS, known.totalPresent());
            details = known.json();
        }
        if (details != null) {
            span.setAttribute(LangfuseAttributes.OBSERVATION_USAGE_DETAILS, details);
        }
    }

    private static void omitUnavailableUsage(Observation.Context context) {
        omitUnavailable(context, LangfuseAttributes.GEN_AI_USAGE_INPUT_TOKENS, false);
        omitUnavailable(context, LangfuseAttributes.GEN_AI_USAGE_OUTPUT_TOKENS, false);
        omitUnavailable(context, LangfuseAttributes.GEN_AI_USAGE_TOTAL_TOKENS, false);
    }

    private static void omitUnavailable(Observation.Context context, String key, boolean present) {
        if (!present) {
            context.removeHighCardinalityKeyValues(key);
            context.removeLowCardinalityKeyValues(key);
        }
    }

    private Span span(Observation.Context context) {
        return OtelSpan.toOtel(getRequiredSpan(context));
    }
}
