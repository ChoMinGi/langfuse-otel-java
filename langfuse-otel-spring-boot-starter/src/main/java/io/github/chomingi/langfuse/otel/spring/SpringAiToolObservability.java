package io.github.chomingi.langfuse.otel.spring;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.DefaultToolCallingManager;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.tool.execution.ToolExecutionExceptionProcessor;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Correlates native Spring AI tool observations in an application-managed tool loop.
 * Use fresh model calls with internal tool execution disabled, and the application-owned
 * ObservationRegistry for both the workflow and tool manager. No spans are created here.
 */
public final class SpringAiToolObservability {
    private static final ThreadLocal<Invocation> CURRENT = new ThreadLocal<>();
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z0-9_.:-]{1,128}");

    private SpringAiToolObservability() {}

    /**
     * Executes the original native tool manager unchanged, attaching correlation only to its
     * observed callbacks on this thread. For parallel branches call this method on each worker
     * with the response that worker handles and propagate the workflow Observation explicitly.
     *
     * @param registry the same registry used by the manager
     * @param manager the application-owned tool manager
     * @param prompt the original prompt for this provider round
     * @param response the original provider response to execute
     * @return the tool manager's original result, including its conversation history
     */
    public static ToolExecutionResult executeToolCalls(ObservationRegistry registry, ToolCallingManager manager,
                                                        Prompt prompt, ChatResponse response) {
        Invocation previous = CURRENT.get();
        Invocation current = null;
        try {
            if (!registry.isNoop() && registry.getCurrentObservation() != null) {
                // The native manager selects the first generation with tool calls, not necessarily choice 0.
                var calls = response.getResults().stream().map(generation -> generation.getOutput())
                        .filter(assistant -> assistant.hasToolCalls()).findFirst()
                        .map(assistant -> assistant.getToolCalls()).orElseGet(List::of);
                current = new Invocation(registry.getCurrentObservation(), calls,
                        manager instanceof DefaultToolCallingManager);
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
        Invocation invocation = CURRENT.get();
        if (invocation == null || context.getParentObservation() != invocation.parent) {
            return null;
        }
        return invocation.match(context.getToolDefinition().name(), context.getToolCallArguments());
    }

    private static final class Invocation {
        private final Observation parent;
        private final List<ToolCall> remaining;
        private final HashSet<String> ambiguousIds = new HashSet<>();
        private final boolean nativeSequentialOrder;

        Invocation(Observation parent, List<ToolCall> calls, boolean nativeSequentialOrder) {
            this.parent = parent;
            this.remaining = new ArrayList<>(calls);
            this.nativeSequentialOrder = nativeSequentialOrder;
            var seen = new HashSet<String>();
            for (ToolCall call : calls) {
                if (!seen.add(call.id())) {
                    ambiguousIds.add(call.id());
                }
            }
        }

        String match(String name, String arguments) {
            int match = -1;
            for (int i = 0; i < remaining.size(); i++) {
                ToolCall candidate = remaining.get(i);
                String expectedArguments = candidate.arguments();
                if (nativeSequentialOrder && !StringUtils.hasText(expectedArguments)) {
                    expectedArguments = "{}"; // Spring normalizes an omitted/blank argument before invoking the callback.
                }
                if (Objects.equals(name, candidate.name()) && Objects.equals(arguments, expectedArguments)) {
                    if (match >= 0) {
                        return null; // A custom manager may reorder otherwise indistinguishable calls.
                    }
                    match = i;
                    if (nativeSequentialOrder) {
                        break;
                    }
                }
            }
            if (match < 0) {
                return null;
            }
            String id = remaining.remove(match).id();
            return isIdentifier(id) && !ambiguousIds.contains(id) ? id : null;
        }
    }
}
