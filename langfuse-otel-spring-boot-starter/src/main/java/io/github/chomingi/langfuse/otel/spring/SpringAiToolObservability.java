package io.github.chomingi.langfuse.otel.spring;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.DefaultToolCallingManager;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.execution.ToolExecutionExceptionProcessor;
import org.springframework.ai.tool.metadata.ToolMetadata;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Correlates native Spring AI tool observations in an application-managed tool loop.
 * Use fresh model calls with internal tool execution disabled, and the application-owned
 * ObservationRegistry for both the workflow and tool manager. No spans are created here.
 */
public final class SpringAiToolObservability {
    private static final Object PROVIDER_TOOL_ID = new Object();
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z0-9_.:-]{1,128}");

    private SpringAiToolObservability() {}

    /**
     * Executes the original native tool manager unchanged, attaching correlation only to its
     * directly configured callback when the native manager's selected generation contains exactly
     * one unambiguous provider call. Resolver-only calls and batches execute unchanged, with no
     * guessed IDs.
     * For parallel branches call this method on each worker with the response containing the single
     * provider call assigned to that worker, and propagate the workflow Observation explicitly.
     *
     * @param registry the same registry used by the manager
     * @param manager the application-owned tool manager
     * @param prompt the original prompt for this provider round
     * @param response the original provider response to execute
     * @return the tool manager's original result, including its conversation history
     */
    public static ToolExecutionResult executeToolCalls(ObservationRegistry registry, ToolCallingManager manager,
                                                        Prompt prompt, ChatResponse response) {
        Prompt executionPrompt = prompt;
        try {
            Observation parent = registry.getCurrentObservation();
            if (manager instanceof DefaultToolCallingManager && !registry.isNoop() && parent != null) {
                executionPrompt = bindExplicitCallbacks(registry, parent, prompt, response);
            }
        } catch (RuntimeException ignored) {
            // Enrichment is optional and cannot change tool execution.
        }
        return manager.executeToolCalls(executionPrompt, response);
    }

    private static Prompt bindExplicitCallbacks(ObservationRegistry registry, Observation parent,
                                                Prompt prompt, ChatResponse response) {
        if (!(prompt.getOptions() instanceof ToolCallingChatOptions options) || options.getToolCallbacks().isEmpty()) {
            return prompt;
        }
        var generations = response.getResults();
        // Both supported Spring AI versions execute the first tool-bearing choice.
        var calls = generations.stream().map(generation -> generation.getOutput())
                .filter(assistant -> assistant.hasToolCalls()).findFirst()
                .map(assistant -> assistant.getToolCalls()).orElseGet(List::of);
        if (calls.size() != 1) {
            return prompt;
        }
        ToolCall call = calls.get(0);
        if (!isIdentifier(call.id()) || generations.stream().flatMap(g -> g.getOutput().getToolCalls().stream())
                .filter(candidate -> call.id().equals(candidate.id())).count() != 1) {
            return prompt;
        }
        if (!(options.copy() instanceof ToolCallingChatOptions copy) || copy == options) {
            return prompt;
        }
        // Only these per-execution callbacks can tag the active native observation, and only
        // when actually invoked. The resolver cannot consume or inherit a pending ID.
        copy.setToolCallbacks(options.getToolCallbacks().stream()
                .<ToolCallback>map(callback -> new BoundCallback(callback, registry, parent,
                        call.name(), call.id())).toList());
        return new Prompt(prompt.getInstructions(), copy);
    }

    /**
     * Marks the native tool observation as failed when an existing exception processor recovers
     * by returning a normal tool result. The processor's result and thrown exceptions are unchanged.
     *
     * @param registry the registry used by the tool manager
     * @param delegate the application's original exception processor
     * @return a processor preserving the original execution policy
     */
    public static ToolExecutionExceptionProcessor observeHandledErrors(ObservationRegistry registry,
                                                                       ToolExecutionExceptionProcessor delegate) {
        return failure -> {
            String result = delegate.process(failure);
            try {
                Observation current = registry.getCurrentObservation();
                if (current != null && current.getContext() instanceof ToolCallingObservationContext) {
                    current.error(failure);
                }
            } catch (RuntimeException ignored) {
                // Do not turn a recovered tool error into an application failure.
            }
            return result;
        };
    }

    static boolean isIdentifier(String value) {
        return value != null && IDENTIFIER.matcher(value).matches();
    }

    static String toolCallId(ToolCallingObservationContext context) {
        return context.get(PROVIDER_TOOL_ID);
    }

    private static final class BoundCallback implements ToolCallback {
        private final ToolCallback delegate;
        private final ObservationRegistry registry;
        private final Observation parent;
        private final String providerName;
        private final String providerId;
        private ToolDefinition definition;

        BoundCallback(ToolCallback delegate, ObservationRegistry registry, Observation parent,
                      String providerName, String providerId) {
            this.delegate = delegate;
            this.registry = registry;
            this.parent = parent;
            this.providerName = providerName;
            this.providerId = providerId;
        }

        @Override
        public ToolDefinition getToolDefinition() {
            definition = delegate.getToolDefinition();
            return definition;
        }

        @Override
        public ToolMetadata getToolMetadata() {
            return delegate.getToolMetadata();
        }

        @Override
        public String call(String input) {
            markCurrentObservation();
            return delegate.call(input);
        }

        @Override
        public String call(String input, ToolContext context) {
            markCurrentObservation();
            return delegate.call(input, context);
        }

        private void markCurrentObservation() {
            try {
                Observation current = registry.getCurrentObservation();
                if (current != null && current.getContext() instanceof ToolCallingObservationContext tool
                        && tool.getParentObservation() == parent && definition != null
                        && tool.getToolDefinition() == definition && providerName.equals(definition.name())) {
                    tool.put(PROVIDER_TOOL_ID, providerId);
                }
            } catch (RuntimeException ignored) {
                // Correlation cannot prevent the underlying application callback from running.
            }
        }

        @Override
        public String toString() {
            return delegate.toString();
        }
    }
}
