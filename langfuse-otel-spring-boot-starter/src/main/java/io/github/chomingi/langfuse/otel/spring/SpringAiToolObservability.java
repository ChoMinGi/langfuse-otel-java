package io.github.chomingi.langfuse.otel.spring;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.DefaultToolCallingManager;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.tool.execution.ToolExecutionExceptionProcessor;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Correlates native Spring AI tool observations in an application-managed tool loop.
 * Use fresh model calls with internal tool execution disabled, and the application-owned
 * ObservationRegistry for both the workflow and tool manager. No spans are created here.
 */
public final class SpringAiToolObservability {
    private static final ThreadLocal<Correlation> CURRENT = new ThreadLocal<>();
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z0-9_.:-]{1,128}");

    private SpringAiToolObservability() {}

    /**
     * Executes the original native tool manager unchanged, attaching correlation only to its
     * observed callback on this thread when the native manager's selected generation contains
     * exactly one provider call. A batch is executed unchanged, without guessing IDs for its spans.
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
        Correlation previous = CURRENT.get();
        Correlation current = null;
        try {
            Observation parent = registry.getCurrentObservation();
            if (manager instanceof DefaultToolCallingManager && parent != null && !registry.isNoop()) {
                // The native manager selects the first tool-bearing choice; custom managers need not.
                var calls = response.getResults().stream().map(generation -> generation.getOutput())
                        .filter(assistant -> assistant.hasToolCalls()).findFirst()
                        .map(assistant -> assistant.getToolCalls()).orElseGet(List::of);
                if (calls.size() == 1 && isIdentifier(calls.get(0).id())) {
                    current = new Correlation(parent, calls.get(0).id());
                }
            }
        } catch (RuntimeException ignored) {
            // Enrichment is optional and cannot change tool execution.
        }
        try {
            if (current == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(current);
            }
            return manager.executeToolCalls(prompt, response);
        } finally {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        }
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
        Correlation current = CURRENT.get();
        if (current == null || context.getParentObservation() != current.parent()) {
            return null;
        }
        CURRENT.remove(); // Even nested tool execution must not inherit this exact provider call.
        return current.id();
    }

    private record Correlation(Observation parent, String id) {}
}
