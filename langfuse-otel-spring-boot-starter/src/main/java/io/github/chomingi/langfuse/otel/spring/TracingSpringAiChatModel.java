package io.github.chomingi.langfuse.otel.spring;

import io.github.chomingi.langfuse.otel.ContentCapturePolicy;
import io.github.chomingi.langfuse.otel.JsonUtils;
import io.github.chomingi.langfuse.otel.LangfuseAttributes;
import io.github.chomingi.langfuse.otel.LangfuseContext;
import io.github.chomingi.langfuse.otel.LangfuseGeneration;
import io.github.chomingi.langfuse.otel.LangfuseOtel;
import io.github.chomingi.langfuse.otel.LangfuseTraceContext;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.ContextKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.EmptyUsage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.Exceptions;
import reactor.core.publisher.Flux;
import reactor.util.context.ContextView;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static reactor.core.publisher.SignalType.CANCEL;

/**
 * Spring AI chat model decorator that records Langfuse generation spans.
 */
public class TracingSpringAiChatModel implements ChatModel {

    private static final Logger log = LoggerFactory.getLogger(TracingSpringAiChatModel.class);
    private static final LangfuseTraceContext EMPTY_TRACE_CONTEXT = LangfuseTraceContext.builder().build();

    private final ChatModel delegate;
    private final LangfuseOtel langfuseOtel;

    /**
     * Creates a tracing decorator for a Spring AI chat model.
     *
     * @param delegate model that performs chat requests
     * @param langfuseOtel tracing integration
     */
    public TracingSpringAiChatModel(ChatModel delegate, LangfuseOtel langfuseOtel) {
        this.delegate = delegate;
        this.langfuseOtel = langfuseOtel;
    }

    @Override
    public ChatResponse call(Prompt prompt) {
        LangfuseGeneration gen = null;
        try {
            gen = new LangfuseGeneration(langfuseOtel.getTracer(), resolveSpanName());
            if (gen.getSpan().isRecording()) {
                gen.system("spring-ai");
                setRequestAttributes(gen, prompt);
            }
        } catch (Throwable failure) {
            InstrumentationFailureSupport.endQuietly(gen);
            gen = null;
            InstrumentationFailureSupport.rethrowIfFatal(failure);
            log.debug("Langfuse instrumentation setup failed, proceeding without tracing", failure);
        }

        try {
            ChatResponse response = delegate.call(prompt);
            try {
                setResponseAttributes(gen, response);
            } catch (Throwable failure) {
                InstrumentationFailureSupport.rethrowIfFatal(failure);
                log.debug("Failed to record response attributes", failure);
            }
            return response;
        } catch (Throwable t) {
            if (gen != null) {
                InstrumentationFailureSupport.recordExceptionQuietly(langfuseOtel, gen, t);
            }
            throw t;
        } finally {
            if (gen != null) {
                InstrumentationFailureSupport.endQuietly(gen);
            }
        }
    }

    @Override
    public Flux<ChatResponse> stream(Prompt prompt) {
        // Each returned Flux has its own key. Each subscription has its own failure state.
        ContextKey<AtomicReference<StreamFailure>> failureKey = ContextKey.named("langfuse-spring-ai-stream-failure");
        return Flux.deferContextual(reactorContext -> {
            Context parentContext;
            LangfuseTraceContext traceContext;
            Span createdSpan = null;
            AtomicBoolean spanEnded;
            BoundedTextAccumulator accumulated;
            AtomicBoolean awaitingText;
            AtomicBoolean streamCompleted;
            AtomicReference<StreamFailure> streamFailure;
            Context invocationContext;
            try {
                parentContext = streamParent(reactorContext, failureKey);
                traceContext = reactorContext.getOrDefault(
                        LangfuseContext.reactorContextKey(), null);
                if (traceContext == null) {
                    // An explicit parent can belong to a different request than the subscribing thread.
                    traceContext = !reactorContext.hasKey(Context.class) && parentContext == Context.current()
                            ? LangfuseContext.current() : LangfuseContext.from(parentContext);
                    if (traceContext == null) traceContext = EMPTY_TRACE_CONTEXT;
                }
                parentContext = LangfuseContext.storeIn(parentContext, traceContext);
                ContentCapturePolicy capturePolicy = Objects.requireNonNull(
                        langfuseOtel.getContentCapturePolicy(),
                        "langfuseOtel.getContentCapturePolicy() must not return null");
                createdSpan = langfuseOtel.getTracer().spanBuilder(resolveSpanName())
                        .setParent(parentContext)
                        .setSpanKind(SpanKind.CLIENT)
                        .setAttribute(LangfuseAttributes.OBSERVATION_TYPE, "generation")
                        .setAttribute(LangfuseAttributes.GEN_AI_OPERATION_NAME, "chat")
                        .setAttribute(LangfuseAttributes.GEN_AI_SYSTEM, "spring-ai")
                        .startSpan();
                boolean recording = createdSpan.isRecording();
                if (recording) {
                    LangfuseContext.applyFrom(createdSpan, parentContext);
                    setRequestAttributesOnSpan(createdSpan, prompt, capturePolicy);
                }
                spanEnded = new AtomicBoolean(false);
                accumulated = recording && capturePolicy.isOutputCaptureEnabled()
                        ? new BoundedTextAccumulator(capturePolicy.getMaxLength())
                        : null;
                awaitingText = new AtomicBoolean(true);
                streamCompleted = new AtomicBoolean(false);
                streamFailure = new AtomicReference<>();
                invocationContext = parentContext.with(createdSpan).with(failureKey, streamFailure);
            } catch (Throwable failure) {
                InstrumentationFailureSupport.endQuietly(createdSpan);
                InstrumentationFailureSupport.rethrowIfFatal(failure);
                log.debug("Langfuse streaming instrumentation setup failed, proceeding without tracing", failure);
                return delegate.stream(prompt);
            }

            Span span = createdSpan;
            Context attemptParent = parentContext;
            StreamUsage streamUsage = new StreamUsage();

            Flux<ChatResponse> delegateStream;
            try {
                delegateStream = Objects.requireNonNull(
                        SpanScopeSupport.call(invocationContext, () -> delegate.stream(prompt)),
                        "delegate.stream(prompt) must not return null");
            } catch (Throwable t) {
                InstrumentationFailureSupport.recordExceptionQuietly(langfuseOtel, span, t);
                endSpan(span, spanEnded);
                Exceptions.throwIfFatal(t);
                return Flux.error(t);
            }

            Flux<ChatResponse> contextBridgedStream = ReactorSpanContextBridge.bridge(
                    delegateStream, invocationContext, traceContext);

            return contextBridgedStream
                    .doOnNext(chunk -> {
                        try {
                            if (!span.isRecording()) return;
                            if (awaitingText.get() || accumulated != null) {
                                String text = responseText(chunk);
                                // Metadata, tool-only and empty chunks can arrive before the first text.
                                if (text != null && !text.isEmpty() && awaitingText.compareAndSet(true, false)) {
                                    span.setAttribute(LangfuseAttributes.OBSERVATION_COMPLETION_START_TIME,
                                            java.time.Instant.now().toString());
                                }
                                if (accumulated != null) accumulated.append(text);
                            }
                        } catch (Throwable failure) {
                            InstrumentationFailureSupport.rethrowIfFatal(failure);
                            if (accumulated != null) accumulated.discard();
                            log.debug("Skipping incomplete streaming output");
                        }
                        try {
                            setStreamResponseAttributesOnSpan(span, chunk, streamUsage);
                        } catch (Throwable failure) {
                            InstrumentationFailureSupport.rethrowIfFatal(failure);
                            log.debug("Failed to record streaming chunk attributes", failure);
                        }
                    })
                    .doOnError(error -> streamFailure.set(new StreamFailure(span, attemptParent, error)))
                    .doOnComplete(() -> streamCompleted.set(true))
                    .doFinally(signalType -> {
                        boolean cancelled = signalType == CANCEL && !streamCompleted.get();
                        try {
                            StreamFailure failure = streamFailure.getAndSet(null);
                            if (!span.isRecording()) return;
                            if (failure != null) {
                                InstrumentationFailureSupport.recordExceptionQuietly(
                                        langfuseOtel, span, failure.cause);
                            } else if (streamCompleted.get()
                                    && !cancelled
                                    && accumulated != null
                                    && !accumulated.overflowed()
                                    && accumulated.length() > 0) {
                                langfuseOtel.recordOutput(span, accumulated.toString());
                            } else if (cancelled) {
                                span.setAttribute(LangfuseAttributes.OBSERVATION_STATUS_MESSAGE, "cancelled");
                            }
                        } catch (Throwable failure) {
                            InstrumentationFailureSupport.rethrowIfFatal(failure);
                        } finally {
                            endSpan(span, spanEnded);
                        }
                    });
        });
    }

    private static Context streamParent(ContextView reactorContext,
                                        ContextKey<AtomicReference<StreamFailure>> failureKey) {
        if (reactorContext.hasKey(Context.class)) {
            return reactorContext.get(Context.class);
        }
        // retry() can resubscribe inside onError while the failed generation is still current.
        Context current = Context.current();
        AtomicReference<StreamFailure> state = current.get(failureKey);
        StreamFailure failure = state == null ? null : state.get();
        if (failure != null && Span.fromContext(current) == failure.span) {
            return failure.parent;
        }
        return current;
    }

    private static final class StreamFailure {
        private final Span span;
        private final Context parent;
        private final Throwable cause;

        private StreamFailure(Span span, Context parent, Throwable cause) {
            this.span = span;
            this.parent = parent;
            this.cause = cause;
        }
    }

    @Override
    public ChatOptions getDefaultOptions() {
        return delegate.getDefaultOptions();
    }

    private String resolveSpanName() {
        return ModelSpanNameSupport.resolve(delegate, "chat", "ChatModel", "ChatClient");
    }

    private void setRequestAttributes(LangfuseGeneration gen, Prompt prompt) {
        if (gen == null) return;

        ChatOptions options = prompt.getOptions();
        if (options == null) {
            options = delegate.getDefaultOptions();
        }
        if (options != null) {
            String model = requestModel(prompt, options);
            if (model != null && !model.isBlank()) gen.model(model);
            if (options.getTemperature() != null) gen.temperature(options.getTemperature());
            if (options.getMaxTokens() != null) gen.maxTokens(options.getMaxTokens());
            if (options.getTopP() != null) gen.topP(options.getTopP());
        }

        if (langfuseOtel.getContentCapturePolicy().isInputCaptureEnabled()) {
            langfuseOtel.recordInput(gen, toJsonMessages(prompt.getInstructions()));
        }
    }

    private String toJsonMessages(List<Message> messages) {
        StringBuilder inputBuilder = new StringBuilder("[");
        for (int i = 0; i < messages.size(); i++) {
            Message msg = messages.get(i);
            if (i > 0) inputBuilder.append(",");
            inputBuilder.append("{\"role\":\"")
                    .append(msg.getMessageType().getValue())
                    .append("\",\"content\":\"")
                    .append(JsonUtils.escapeJson(msg.getText()))
                    .append("\"}");
        }
        inputBuilder.append("]");
        return inputBuilder.toString();
    }

    private void setResponseAttributes(LangfuseGeneration gen, ChatResponse response) {
        if (gen == null || response == null || !gen.getSpan().isRecording()) return;

        ChatResponseMetadata metadata = response.getMetadata();
        if (metadata != null) {
            ModelIdentitySupport.recordResponse(gen.getSpan(), metadata.getModel());

            Usage usage = metadata.getUsage();
            if (usage != null && !(usage instanceof EmptyUsage)) {
                ModelUsageDetails.recordCounts(gen.getSpan(), usage.getPromptTokens(),
                        usage.getCompletionTokens(), usage.getTotalTokens());
            }
        }

        if (langfuseOtel.getContentCapturePolicy().isOutputCaptureEnabled()) {
            String text = responseText(response);
            if (text != null) langfuseOtel.recordOutput(gen, text);
        }
    }

    private static String responseText(ChatResponse response) {
        // Spring AI 1.x getResult() can return null on a metadata-only response.
        return Optional.ofNullable(response.getResult())
                .map(Generation::getOutput)
                .map(AssistantMessage::getText)
                .orElse(null);
    }

    private void setRequestAttributesOnSpan(Span span, Prompt prompt,
                                            ContentCapturePolicy capturePolicy) {
        ChatOptions options = prompt.getOptions();
        if (options == null) {
            options = delegate.getDefaultOptions();
        }
        if (options != null) {
            String model = requestModel(prompt, options);
            if (model != null && !model.isBlank()) span.setAttribute(LangfuseAttributes.GEN_AI_REQUEST_MODEL, model);
            if (options.getTemperature() != null) span.setAttribute(LangfuseAttributes.GEN_AI_REQUEST_TEMPERATURE, options.getTemperature());
            if (options.getMaxTokens() != null) span.setAttribute(LangfuseAttributes.GEN_AI_REQUEST_MAX_TOKENS, (long) options.getMaxTokens());
            if (options.getTopP() != null) span.setAttribute(LangfuseAttributes.GEN_AI_REQUEST_TOP_P, options.getTopP());
        }
        if (capturePolicy.isInputCaptureEnabled()) {
            langfuseOtel.recordInput(span, toJsonMessages(prompt.getInstructions()));
        }
    }

    private String requestModel(Prompt prompt, ChatOptions options) {
        String model = options.getModel();
        if (model == null && prompt.getOptions() != null) {
            ChatOptions defaults = delegate.getDefaultOptions();
            return defaults == null ? null : defaults.getModel();
        }
        return model;
    }

    private void setStreamResponseAttributesOnSpan(Span span, ChatResponse chunk, StreamUsage streamUsage) {
        if (chunk == null) return;
        ChatResponseMetadata metadata = chunk.getMetadata();
        if (metadata == null) return;

        ModelIdentitySupport.recordResponse(span, metadata.getModel());
        Usage usage = metadata.getUsage();
        if (usage != null && !(usage instanceof EmptyUsage)) {
            streamUsage.record(span, usage);
        }
    }

    private static final class StreamUsage {
        private boolean positiveInput;
        private boolean positiveOutput;
        private boolean positiveTotal;

        void record(Span span, Usage usage) {
            positiveInput = recordCount(span, LangfuseAttributes.GEN_AI_USAGE_INPUT_TOKENS,
                    usage.getPromptTokens(), positiveInput);
            positiveOutput = recordCount(span, LangfuseAttributes.GEN_AI_USAGE_OUTPUT_TOKENS,
                    usage.getCompletionTokens(), positiveOutput);
            positiveTotal = recordCount(span, LangfuseAttributes.GEN_AI_USAGE_TOTAL_TOKENS,
                    usage.getTotalTokens(), positiveTotal);
        }

        private static boolean recordCount(Span span, String key, Integer count, boolean hasPositive) {
            // Keep the previous last-positive behavior while preserving explicitly zero-only counts.
            if (count != null && (count > 0 || (count == 0 && !hasPositive))) {
                span.setAttribute(key, count.longValue());
            }
            return hasPositive || (count != null && count > 0);
        }
    }

    private static void endSpan(Span span, AtomicBoolean spanEnded) {
        if (spanEnded.compareAndSet(false, true)) {
            InstrumentationFailureSupport.endQuietly(span);
        }
    }
}
