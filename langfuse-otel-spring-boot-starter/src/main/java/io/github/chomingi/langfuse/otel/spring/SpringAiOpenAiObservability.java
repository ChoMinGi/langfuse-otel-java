package io.github.chomingi.langfuse.otel.spring;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.contextpropagation.ObservationThreadLocalAccessor;
import org.aopalliance.intercept.MethodInterceptor;
import org.aopalliance.intercept.MethodInvocation;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.http.ResponseEntity;
import reactor.core.publisher.Flux;

import java.util.Objects;
import java.util.function.Supplier;

/** Connects Spring AI OpenAI chat completions to their native model observation before aggregation. */
public final class SpringAiOpenAiObservability {

    private SpringAiOpenAiObservability() {}

    /**
     * Instruments a manually constructed Spring AI OpenAI API. Use the returned client
     * when building the model. Spring-managed API beans are handled automatically in
     * native mode with usage validation enabled. Already wrapped or custom subclasses
     * are returned unchanged.
     *
     * @param api Spring AI client
     * @param registry registry used by the model
     * @return the client to supply to the model
     */
    public static OpenAiApi instrument(OpenAiApi api, ObservationRegistry registry) {
        Objects.requireNonNull(registry, "registry");
        return wrap(Objects.requireNonNull(api, "api"), () -> registry);
    }

    static OpenAiApi wrap(OpenAiApi api, Supplier<ObservationRegistry> registries) {
        if (api.getClass() != OpenAiApi.class) return api;
        ProxyFactory proxy = new ProxyFactory(api);
        proxy.setProxyTargetClass(true);
        proxy.addAdvice((MethodInterceptor) invocation -> intercept(invocation, registries));
        return (OpenAiApi) proxy.getProxy();
    }

    private static Object intercept(MethodInvocation invocation, Supplier<ObservationRegistry> registries)
            throws Throwable {
        var method = invocation.getMethod();
        if (method.getParameterCount() != 2) return invocation.proceed();
        if ("chatCompletionStream".equals(method.getName())) {
            // Spring builds this Flux before starting the model observation. Its subscriber
            // context is the only place where the correct per-round observation is available.
            Object original = invocation.proceed();
            if (!(original instanceof Flux<?> flux)) return original;
            return flux.transformDeferredContextual((source, context) -> {
                Object value = context.getOrDefault(ObservationThreadLocalAccessor.KEY, null);
                var state = value instanceof Observation obs ? SpringAiUsageValidation.from(obs) : null;
                if (state == null) return source;
                state.beginStream();
                return source.doOnNext(item -> inspectChunk(state, item))
                        .doOnComplete(state::complete)
                        .doOnError(ignored -> state.failed())
                        .doOnCancel(state::cancel);
            });
        }
        if (!"chatCompletionEntity".equals(method.getName())) return invocation.proceed();
        var state = current(registries);
        if (state == null) return invocation.proceed();
        state.begin();
        Object result;
        try {
            result = invocation.proceed();
        } catch (Throwable failure) {
            state.failed();
            throw failure;
        }
        try {
            if (result instanceof ResponseEntity<?> response && response.getBody() instanceof OpenAiApi.ChatCompletion body) {
                inspectUsage(state, body.usage());
            }
        } catch (Throwable failure) {
            InstrumentationFailureSupport.rethrowIfFatal(failure);
        }
        state.complete();
        return result;
    }

    private static SpringAiUsageValidation current(Supplier<ObservationRegistry> registries) {
        try {
            var registry = registries.get();
            return registry == null ? null : SpringAiUsageValidation.from(registry.getCurrentObservation());
        } catch (Throwable failure) {
            InstrumentationFailureSupport.rethrowIfFatal(failure);
            return null;
        }
    }

    private static void inspectChunk(SpringAiUsageValidation state, Object item) {
        if (!(item instanceof OpenAiApi.ChatCompletionChunk chunk)) return;
        try {
            inspectUsage(state, chunk.usage());
            if (!state.waitingForText() || chunk.choices() == null) return;
            for (var choice : chunk.choices()) {
                if (choice != null && choice.delta() != null
                        && choice.delta().rawContent() instanceof String text && !text.isEmpty()) {
                    state.text();
                    return;
                }
            }
        } catch (Throwable failure) {
            InstrumentationFailureSupport.rethrowIfFatal(failure);
        }
    }

    private static void inspectUsage(SpringAiUsageValidation state, OpenAiApi.Usage usage) {
        if (usage == null) return;
        var prompt = usage.promptTokensDetails();
        var completion = usage.completionTokenDetails();
        state.usage(new SpringAiUsageValidation.Counts(usage.promptTokens(), usage.completionTokens(),
                usage.totalTokens(), prompt == null ? null : prompt.cachedTokens(),
                completion == null ? null : completion.reasoningTokens()));
    }
}
