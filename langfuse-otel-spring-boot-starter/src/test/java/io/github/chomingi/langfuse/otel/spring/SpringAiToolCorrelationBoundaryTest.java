package io.github.chomingi.langfuse.otel.spring;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SpringAiToolCorrelationBoundaryTest {
    private static final String NAME = "same_coupon_tool";
    private static final String ARGUMENTS = "{\"coupon\":\"sample\"}";

    @Test
    void aResolverReenteringTheSameToolUnderTheSameParentCannotStealTheOuterId() {
        var fixture = new Fixture();
        var inner = fixture.manager();
        var innerPrompt = prompt(callback("inner"));
        var outerCallback = callback("outer");
        var outer = ToolCallingManager.builder().observationRegistry(fixture.registry)
                .toolCallbackResolver(name -> {
                    assertThat(name).isEqualTo(NAME);
                    assertResult(inner.executeToolCalls(innerPrompt, response("provider_inner")), "provider_inner", "inner");
                    return outerCallback;
                }).build();

        fixture.inWorkflow(() -> {
            assertResult(SpringAiToolObservability.executeToolCalls(fixture.registry, outer, prompt(),
                    response("provider_outer")), "provider_outer", "outer");
            // The same thread and workflow can safely run a directly bound call afterward.
            assertResult(SpringAiToolObservability.executeToolCalls(fixture.registry, inner, innerPrompt,
                    response("provider_next")), "provider_next", "inner");
        });
        assertThat(fixture.ids).containsExactly(null, null, "provider_next");
    }

    @Test
    void duplicateProviderIdAcrossChoicesAndInvalidIdAreNotCorrelated() {
        var fixture = new Fixture();
        var manager = fixture.manager();
        var prompt = prompt(callback("result"));
        fixture.inWorkflow(() -> {
            var duplicate = new ChatResponse(List.of(choice("provider_duplicate"), choice("provider_duplicate")));
            assertResult(SpringAiToolObservability.executeToolCalls(fixture.registry, manager, prompt, duplicate),
                    "provider_duplicate", "result");
            assertResult(SpringAiToolObservability.executeToolCalls(fixture.registry, manager, prompt,
                    response("bad\nprovider")), "bad\nprovider", "result");
            assertResult(SpringAiToolObservability.executeToolCalls(fixture.registry, manager, prompt,
                    response("provider_good")), "provider_good", "result");
        });
        assertThat(fixture.ids).containsExactly(null, null, "provider_good");
    }

    @Test
    void nestedBoundCallsAndExceptionsDoNotLeakIntoLaterNativeCalls() {
        var fixture = new Fixture();
        var manager = fixture.manager();
        var innerPrompt = prompt(callback("inner"));
        var outerPrompt = prompt(callback(input -> {
            assertResult(SpringAiToolObservability.executeToolCalls(fixture.registry, manager, innerPrompt,
                    response("provider_inner")), "provider_inner", "inner");
            return "outer";
        }));
        var thrown = new IllegalStateException("synthetic tool failure");
        fixture.inWorkflow(() -> {
            assertResult(SpringAiToolObservability.executeToolCalls(fixture.registry, manager, outerPrompt,
                    response("provider_outer")), "provider_outer", "outer");
            var throwing = prompt(callback(input -> { throw thrown; }));
            assertThatThrownBy(() -> SpringAiToolObservability.executeToolCalls(fixture.registry, manager, throwing,
                    response("provider_throw"))).isSameAs(thrown);
            var resolverFailure = new IllegalArgumentException("synthetic resolver failure");
            var failingResolver = ToolCallingManager.builder().observationRegistry(fixture.registry)
                    .toolCallbackResolver(name -> { throw resolverFailure; }).build();
            assertThatThrownBy(() -> SpringAiToolObservability.executeToolCalls(fixture.registry, failingResolver,
                    prompt(), response("resolver_failed"))).isSameAs(resolverFailure);
            assertResult(manager.executeToolCalls(innerPrompt, response("provider_unwrapped")), "provider_unwrapped", "inner");
            assertResult(SpringAiToolObservability.executeToolCalls(fixture.registry, manager, innerPrompt,
                    response("provider_reuse")), "provider_reuse", "inner");
        });
        assertThat(fixture.ids).containsExactly("provider_outer", "provider_inner", "provider_throw", null,
                "provider_reuse");
    }

    @Test
    void overlappingRequestsReuseTheSameCallbackWithoutChangingNativeExecution() throws Exception {
        var registry = ObservationRegistry.create();
        var byContext = new ConcurrentHashMap<String, String>();
        var executionCounts = new ConcurrentHashMap<String, AtomicInteger>();
        var ready = new CyclicBarrier(2);
        var definition = ToolDefinition.builder().name(NAME).description("Same callback fixture")
                .inputSchema("{\"type\":\"object\"}").build();
        var metadata = ToolMetadata.builder().returnDirect(true).build();
        var tenantA = new Object();
        var tenantB = new Object();
        var contexts = Map.of("first", tenantA, "second", tenantB, "unwrapped", tenantA);
        registry.observationConfig().observationHandler(new ObservationHandler<ToolCallingObservationContext>() {
            @Override
            public boolean supportsContext(Observation.Context context) {
                return context instanceof ToolCallingObservationContext;
            }

            @Override
            public void onStop(ToolCallingObservationContext context) {
                assertThat(context.getToolDefinition()).isSameAs(definition);
                assertThat(context.getToolMetadata()).isSameAs(metadata);
                String id = SpringAiToolObservability.toolCallId(context);
                String old = byContext.putIfAbsent(context.getToolCallArguments(), id == null ? "<absent>" : id);
                assertThat(old).isNull();
            }
        });
        ToolCallback shared = new ToolCallback() {
            @Override public ToolDefinition getToolDefinition() { return definition; }
            @Override public ToolMetadata getToolMetadata() { return metadata; }
            @Override public String call(String input) { throw new AssertionError("ToolContext was lost"); }
            @Override public String call(String input, ToolContext context) {
                assertThat(context.getContext().get("tenant")).isSameAs(contexts.get(input));
                executionCounts.computeIfAbsent(input, ignored -> new AtomicInteger()).incrementAndGet();
                if (!input.equals("unwrapped")) {
                    try {
                        ready.await(5, TimeUnit.SECONDS);
                    } catch (Exception failure) {
                        throw new AssertionError("Callbacks did not actually overlap", failure);
                    }
                }
                return "result-" + input;
            }
        };
        var manager = ToolCallingManager.builder().observationRegistry(registry).build();
        var executor = Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(() -> verifySharedCall(registry, manager, shared, tenantA, "first", true));
            var second = executor.submit(() -> verifySharedCall(registry, manager, shared, tenantB, "second", true));
            first.get(8, TimeUnit.SECONDS);
            second.get(8, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }
        verifySharedCall(registry, manager, shared, tenantA, "unwrapped", false);
        assertThat(byContext).containsExactlyInAnyOrderEntriesOf(Map.of(
                "first", "provider_first", "second", "provider_second", "unwrapped", "<absent>"));
        assertThat(executionCounts).hasSize(3).allSatisfy((key, count) -> assertThat(count).hasValue(1));
    }

    private static void verifySharedCall(ObservationRegistry registry, ToolCallingManager manager,
                                         ToolCallback shared, Object tenant, String input, boolean instrumented) {
        Observation.createNotStarted("shared-callback-workflow", registry).observe(() -> {
            var options = ToolCallingChatOptions.builder().toolCallbacks(shared)
                    .toolContext(Map.of("tenant", tenant)).build();
            var prompt = new Prompt("Synthetic shared callback", options);
            String id = "provider_" + input;
            var response = new ChatResponse(List.of(choice(id, input)));
            var result = instrumented
                    ? SpringAiToolObservability.executeToolCalls(registry, manager, prompt, response)
                    : manager.executeToolCalls(prompt, response);
            assertThat(result.returnDirect()).isTrue();
            assertResult(result, id, "result-" + input);
            assertThat(options.getToolCallbacks()).singleElement().isSameAs(shared);
            assertThat(options.getToolContext().get("tenant")).isSameAs(tenant);
        });
    }

    private static final class Fixture {
        final ObservationRegistry registry = ObservationRegistry.create();
        final List<String> ids = new ArrayList<>();

        Fixture() {
            registry.observationConfig().observationHandler(new ObservationHandler<ToolCallingObservationContext>() {
                private final java.util.Map<ToolCallingObservationContext, Integer> indices =
                        new java.util.IdentityHashMap<>();

                @Override
                public boolean supportsContext(Observation.Context context) {
                    return context instanceof ToolCallingObservationContext;
                }

                @Override
                public void onStart(ToolCallingObservationContext context) {
                    assertThat(context.getToolDefinition().name()).isEqualTo(NAME);
                    assertThat(context.getToolCallArguments()).isEqualTo(ARGUMENTS);
                    indices.put(context, ids.size());
                    ids.add(SpringAiToolObservability.toolCallId(context)); // exposes the old onStart behavior on fcd96b3
                }

                @Override
                public void onStop(ToolCallingObservationContext context) {
                    int index = indices.remove(context);
                    String id = SpringAiToolObservability.toolCallId(context);
                    if (id != null) {
                        ids.set(index, id);
                    }
                }
            });
        }

        ToolCallingManager manager() {
            return ToolCallingManager.builder().observationRegistry(registry).build();
        }

        void inWorkflow(Runnable work) {
            Observation.createNotStarted("boundary-workflow", registry).observe(work);
        }
    }

    private static Prompt prompt(ToolCallback... callbacks) {
        return new Prompt("A synthetic coupon question", ToolCallingChatOptions.builder().toolCallbacks(callbacks).build());
    }

    private static ToolCallback callback(String result) {
        return callback(input -> result);
    }

    private static ToolCallback callback(Function<String, String> implementation) {
        var definition = ToolDefinition.builder().name(NAME).description("A coupon fixture")
                .inputSchema("{\"type\":\"object\"}").build();
        return new ToolCallback() {
            @Override public ToolDefinition getToolDefinition() { return definition; }
            @Override public String call(String input) { return implementation.apply(input); }
            @Override public String call(String input, ToolContext context) { return call(input); }
        };
    }

    private static ChatResponse response(String id) {
        return new ChatResponse(List.of(choice(id)));
    }

    private static Generation choice(String id) {
        return choice(id, ARGUMENTS);
    }

    private static Generation choice(String id, String arguments) {
        return new Generation(new AssistantMessage("") {
            @Override public boolean hasToolCalls() { return true; }
            @Override public List<ToolCall> getToolCalls() {
                return List.of(new ToolCall(id, "function", NAME, arguments));
            }
        });
    }

    private static void assertResult(ToolExecutionResult result, String id, String content) {
        var history = result.conversationHistory();
        var message = (ToolResponseMessage) history.get(history.size() - 1);
        assertThat(message.getResponses()).singleElement().satisfies(raw -> {
            assertThat(raw.id()).isEqualTo(id);
            assertThat(raw.responseData()).isEqualTo(content);
        });
    }
}
