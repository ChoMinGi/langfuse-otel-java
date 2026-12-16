package io.github.chomingi.langfuse.otel.spring;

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
import org.springframework.ai.chat.metadata.EmptyUsage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.embedding.observation.EmbeddingModelObservationContext;
import org.springframework.ai.image.observation.ImageModelObservationContext;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;

import java.util.List;
import java.util.StringJoiner;

/** Boot selects this instead of its generic tracing handler for supported Spring AI observations. */
final class SpringAiNativeObservationHandler extends DefaultTracingObservationHandler {

    private static final String[] RAW_CONTENT_KEYS = {
        "gen_ai.prompt", "gen_ai.completion", "gen_ai.input.messages", "gen_ai.output.messages",
        "gen_ai.system_instructions", "gen_ai.tool.call.arguments", "gen_ai.tool.call.result",
        LangfuseAttributes.OBSERVATION_INPUT, LangfuseAttributes.OBSERVATION_OUTPUT,
        LangfuseAttributes.TRACE_INPUT, LangfuseAttributes.TRACE_OUTPUT,
        LangfuseAttributes.OBSERVATION_STATUS_MESSAGE
    };

    private final LangfuseOtel langfuse;

    SpringAiNativeObservationHandler(Tracer tracer, LangfuseOtel langfuse) {
        super(tracer);
        this.langfuse = langfuse;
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
                var metadata = response == null ? null : response.getMetadata();
                if (metadata != null) {
                    String model = metadata.getModel();
                    if (model != null && !model.isBlank()) {
                        span.setAttribute(LangfuseAttributes.OBSERVATION_MODEL, model);
                    }
                    recordUsage(span, metadata.getUsage());
                }
                if (langfuse.getContentCapturePolicy().isInputCaptureEnabled()) {
                    langfuse.recordInput(span, chat.getRequest().getContents());
                }
                if (context.getError() == null && response != null
                        && langfuse.getContentCapturePolicy().isOutputCaptureEnabled()) {
                    List<String> contents = response.getResults().stream()
                            .map(g -> g.getOutput().getText()).filter(t -> t != null).toList();
                    if (!contents.isEmpty()) {
                        langfuse.recordOutput(span, contents.size() == 1 ? contents.get(0) : contents);
                    }
                }
            } else if (context instanceof ToolCallingObservationContext tool) {
                langfuse.recordInput(span, tool.getToolCallArguments());
                if (context.getError() == null) {
                    langfuse.recordOutput(span, tool.getToolCallResult());
                }
            } else if (context instanceof EmbeddingModelObservationContext embedding
                    && langfuse.getContentCapturePolicy().isInputCaptureEnabled()) {
                langfuse.recordInput(span, embedding.getRequest().getInstructions());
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

    private static void recordUsage(Span span, Usage usage) {
        if (usage == null || usage instanceof EmptyUsage) {
            return;
        }
        StringJoiner details = new StringJoiner(",", "{", "}");
        addTokenCount(details, "input", usage.getPromptTokens());
        addTokenCount(details, "output", usage.getCompletionTokens());
        addTokenCount(details, "total", usage.getTotalTokens());
        if (details.length() > 2) {
            span.setAttribute(LangfuseAttributes.OBSERVATION_USAGE_DETAILS, details.toString());
        }
    }

    private static void addTokenCount(StringJoiner details, String key, Integer count) {
        if (count != null && count >= 0) {
            details.add("\"" + key + "\":" + count);
        }
    }

    private Span span(Observation.Context context) {
        return OtelSpan.toOtel(getRequiredSpan(context));
    }
}
