package io.github.chomingi.langfuse.otel;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.ContextKey;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.trace.ReadWriteSpan;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * Context for propagating trace-wide Langfuse attributes to observations.
 *
 * <p>The setter API remains for synchronous and legacy integrations. New integrations should create an immutable
 * {@link LangfuseTraceContext} and propagate it with {@link #storeIn(Context, LangfuseTraceContext)}. Reactive
 * integrations can store the same value under {@link #reactorContextKey()} without relying on thread affinity.
 * Legacy mutations can override immutable metadata only inside {@link #makeCurrent(LangfuseTraceContext)}, which
 * provides the restoration boundary. An independent OTel callback cannot read or change that scope's
 * thread-local values. To use the setters in the callback, open its own Langfuse scope.</p>
 */
public final class LangfuseContext {

    private static final ContextKey<Object> OTEL_CONTEXT_KEY =
            ContextKey.named("langfuse-trace-context");
    private static final ContextKey<LangfuseTraceState> TRACE_STATE_CONTEXT_KEY =
            ContextKey.named("langfuse-trace-state");
    private static final Object REACTOR_CONTEXT_KEY = new Object();
    private static final LangfuseTraceContext EMPTY_CONTEXT = LangfuseTraceContext.builder().build();
    private static final ThreadLocal<String> USER_ID = new ThreadLocal<>();
    private static final ThreadLocal<String> SESSION_ID = new ThreadLocal<>();
    private static final ThreadLocal<List<String>> TAGS = new ThreadLocal<>();
    private static final ThreadLocal<String> ENVIRONMENT = new ThreadLocal<>();
    private static final ThreadLocal<ManagedScope> MANAGED_SCOPE = new ThreadLocal<>();

    // The same immutable metadata may be reused by independent requests.
    // Only the scope that installed the thread-local values can override its snapshot.
    private static final class ManagedScope {
        private final LangfuseTraceContext metadata;

        private ManagedScope(LangfuseTraceContext metadata) {
            this.metadata = metadata;
        }
    }

    private LangfuseContext() {}

    /**
     * Returns the stable key used to store {@link LangfuseTraceContext} in a Reactor Context.
     *
     * @return the Reactor context key
     */
    public static Object reactorContextKey() {
        return REACTOR_CONTEXT_KEY;
    }

    /**
     * Adds Langfuse request metadata to an OpenTelemetry context.
     *
     * @param context source context
     * @param traceContext metadata to store
     * @return a context containing the metadata
     * @throws IllegalArgumentException if either argument is {@code null}
     */
    public static Context storeIn(Context context, LangfuseTraceContext traceContext) {
        if (context == null) {
            throw new IllegalArgumentException("context must not be null");
        }
        if (traceContext == null) {
            throw new IllegalArgumentException("traceContext must not be null");
        }
        return context.with(OTEL_CONTEXT_KEY, traceContext);
    }

    /**
     * Returns metadata stored in an OpenTelemetry context.
     *
     * @param context context to read; may be {@code null}
     * @return stored metadata, or {@code null} when absent
     */
    public static LangfuseTraceContext from(Context context) {
        LangfuseTraceState traceState = traceStateFrom(context);
        if (traceState != null) return traceState.snapshot();
        return storedMetadata(storedValue(context));
    }

    private static LangfuseTraceContext storedMetadata(Object stored) {
        if (stored instanceof ManagedScope) return ((ManagedScope) stored).metadata;
        return stored instanceof LangfuseTraceContext
                ? (LangfuseTraceContext) stored
                : null;
    }

    static Context storeTraceState(Context context, LangfuseTraceState traceState) {
        return context.with(TRACE_STATE_CONTEXT_KEY, traceState);
    }

    // Only the scope that installed the local overrides can contribute them to an implicit parent.
    static LangfuseTraceContext implicitObservationSnapshot(Context parent) {
        ManagedScope scope = MANAGED_SCOPE.get();
        return scope != null && storedValue(parent) == scope ? current() : from(parent);
    }

    // Install before span creation so processors and wrappers resolve the same immutable snapshot.
    static Context storeObservationSnapshot(Context parent, LangfuseTraceContext snapshot) {
        LangfuseTraceState state = new LangfuseTraceState(snapshot, false);
        state.freeze();
        return storeTraceState(storeIn(parent, snapshot), state);
    }

    static LangfuseTraceState traceStateFrom(Context context) {
        return context == null ? null : context.get(TRACE_STATE_CONTEXT_KEY);
    }

    /**
     * Makes immutable Langfuse metadata current for synchronous work and restores the previous values on close.
     *
     * @param traceContext metadata to make current
     * @return a scope that restores the previous metadata
     * @throws IllegalArgumentException if {@code traceContext} is {@code null}
     */
    public static Scope makeCurrent(LangfuseTraceContext traceContext) {
        if (traceContext == null) {
            throw new IllegalArgumentException("traceContext must not be null");
        }

        String previousUserId = USER_ID.get();
        String previousSessionId = SESSION_ID.get();
        List<String> previousTags = TAGS.get();
        String previousEnvironment = ENVIRONMENT.get();
        ManagedScope previousManagedScope = MANAGED_SCOPE.get();

        ManagedScope managedScope = new ManagedScope(traceContext);
        setLocal(traceContext);
        MANAGED_SCOPE.set(managedScope);
        Scope otelScope;
        try {
            otelScope = Context.current().with(OTEL_CONTEXT_KEY, managedScope).makeCurrent();
        } catch (RuntimeException | Error failure) {
            restoreLegacy(previousUserId, previousSessionId, previousTags, previousEnvironment,
                    previousManagedScope);
            throw failure;
        }
        return restoringScope(otelScope,
                () -> restoreLegacy(previousUserId, previousSessionId, previousTags, previousEnvironment,
                        previousManagedScope));
    }

    static Scope restoringScope(Scope otelScope, Runnable restoreAction) {
        return new Scope() {
            private boolean closed;

            @Override
            public void close() {
                if (closed) return;
                closed = true;
                try {
                    otelScope.close();
                } finally {
                    restoreAction.run();
                }
            }
        };
    }

    /**
     * Sets the legacy thread-local user identifier. This mutation is ignored while immutable
     * metadata installed outside {@link #makeCurrent(LangfuseTraceContext)} is current.
     *
     * @param userId user identifier; may be {@code null}
     */
    public static void setUserId(String userId) {
        LangfuseTraceState traceState = traceStateFrom(Context.current());
        if (traceState != null) {
            traceState.userId(userId);
            return;
        }
        if (!legacyMutationAllowed()) return;
        USER_ID.set(userId);
    }

    /**
     * Returns the current user identifier.
     *
     * @return the user identifier, or {@code null}
     */
    public static String getUserId() {
        LangfuseTraceContext traceContext = currentSnapshot();
        return traceContext != null ? traceContext.getUserId() : USER_ID.get();
    }

    /**
     * Sets the legacy thread-local session identifier. This mutation is ignored while immutable
     * metadata installed outside {@link #makeCurrent(LangfuseTraceContext)} is current.
     *
     * @param sessionId session identifier; may be {@code null}
     */
    public static void setSessionId(String sessionId) {
        LangfuseTraceState traceState = traceStateFrom(Context.current());
        if (traceState != null) {
            traceState.sessionId(sessionId);
            return;
        }
        if (!legacyMutationAllowed()) return;
        SESSION_ID.set(sessionId);
    }

    /**
     * Returns the current session identifier.
     *
     * @return the session identifier, or {@code null}
     */
    public static String getSessionId() {
        LangfuseTraceContext traceContext = currentSnapshot();
        return traceContext != null ? traceContext.getSessionId() : SESSION_ID.get();
    }

    /**
     * Snapshots the legacy thread-local trace tags. This mutation is ignored while immutable metadata
     * installed outside {@link #makeCurrent(LangfuseTraceContext)} is current.
     *
     * @param tags trace tags; must not be {@code null}
     * @throws NullPointerException if {@code tags} is {@code null}
     */
    public static void setTags(String... tags) {
        Objects.requireNonNull(tags, "tags");
        LangfuseTraceState traceState = traceStateFrom(Context.current());
        if (traceState != null) {
            traceState.tags(tags);
            return;
        }
        if (!legacyMutationAllowed()) return;
        TAGS.set(Collections.unmodifiableList(Arrays.asList(tags.clone())));
    }

    /**
     * Returns the current trace tags as an unmodifiable list.
     *
     * @return trace tags, never {@code null}
     */
    public static List<String> getTags() {
        LangfuseTraceContext traceContext = currentSnapshot();
        return traceContext != null ? traceContext.getTags() : getLocalTags();
    }

    /**
     * Sets the legacy thread-local environment. This mutation is ignored while immutable metadata
     * installed outside {@link #makeCurrent(LangfuseTraceContext)} is current.
     *
     * @param environment environment name; may be {@code null}
     */
    public static void setEnvironment(String environment) {
        LangfuseTraceState traceState = traceStateFrom(Context.current());
        if (traceState != null) {
            traceState.environment(environment);
            return;
        }
        if (!legacyMutationAllowed()) return;
        ENVIRONMENT.set(environment);
    }

    /**
     * Returns the current environment.
     *
     * @return the environment, or {@code null}
     */
    public static String getEnvironment() {
        LangfuseTraceContext traceContext = currentSnapshot();
        return traceContext != null ? traceContext.getEnvironment() : ENVIRONMENT.get();
    }

    /**
     * Returns an immutable snapshot of the current OTel or legacy thread-local values.
     *
     * @return current request metadata
     */
    public static LangfuseTraceContext current() {
        LangfuseTraceContext snapshot = currentSnapshot();
        return snapshot != null ? snapshot : legacyCurrent();
    }

    // Return null only when this context may read the local setters. An independent
    // callback with no metadata must see an empty snapshot until its scope closes.
    private static LangfuseTraceContext currentSnapshot() {
        Context context = Context.current();
        LangfuseTraceState traceState = traceStateFrom(context);
        if (traceState != null) return traceState.snapshot();
        Object stored = storedValue(context);
        if (ownsThreadLocals(stored)) return null;
        return stored == null ? EMPTY_CONTEXT : storedMetadata(stored);
    }

    private static LangfuseTraceContext legacyCurrent() {
        ManagedScope scope = MANAGED_SCOPE.get();
        LangfuseTraceContext.Builder builder = scope == null
                ? LangfuseTraceContext.builder()
                : scope.metadata.toBuilder();
        return builder
                .userId(USER_ID.get())
                .sessionId(SESSION_ID.get())
                .tags(getLocalTags())
                .environment(ENVIRONMENT.get())
                .build();
    }

    /**
     * Clears legacy thread-local metadata. This mutation is ignored while immutable metadata
     * installed outside {@link #makeCurrent(LangfuseTraceContext)} is current.
     */
    public static void clear() {
        LangfuseTraceState traceState = traceStateFrom(Context.current());
        if (traceState != null) {
            traceState.clearLegacyRouting();
            return;
        }
        if (!legacyMutationAllowed()) return;
        USER_ID.remove();
        SESSION_ID.remove();
        TAGS.remove();
        ENVIRONMENT.remove();
    }

    static LangfuseTraceContext forSpan(Context parent) {
        if (parent != Context.current()) return from(parent);
        LangfuseTraceContext snapshot = currentSnapshot();
        if (snapshot != null) return snapshot;
        // An explicit root must not inherit unscoped legacy setters.
        if (MANAGED_SCOPE.get() == null && !Span.fromContext(parent).getSpanContext().isValid()) return null;
        return legacyCurrent();
    }

    /**
     * Applies immutable Langfuse request metadata directly to a library-created span.
     *
     * @param span destination span
     * @param traceContext metadata to apply; {@code null} is ignored
     * @throws IllegalArgumentException if {@code span} is {@code null}
     */
    public static void applyTo(Span span, LangfuseTraceContext traceContext) {
        if (span == null) {
            throw new IllegalArgumentException("span must not be null");
        }
        if (traceContext == null) return;
        if (traceContext.getUserId() != null) {
            span.setAttribute(LangfuseAttributes.TRACE_USER_ID, traceContext.getUserId());
        }
        if (traceContext.getSessionId() != null) {
            span.setAttribute(LangfuseAttributes.TRACE_SESSION_ID, traceContext.getSessionId());
        }
        if (!traceContext.getTags().isEmpty()) {
            span.setAttribute(AttributeKey.stringArrayKey(LangfuseAttributes.TRACE_TAGS), traceContext.getTags());
        }
        if (traceContext.getEnvironment() != null) {
            span.setAttribute(LangfuseAttributes.ENVIRONMENT, traceContext.getEnvironment());
        }
        if (traceContext.getTraceName() != null) {
            span.setAttribute(LangfuseAttributes.TRACE_NAME, traceContext.getTraceName());
        }
        traceContext.getMetadata().forEach((key, value) ->
                span.setAttribute(LangfuseAttributes.TRACE_METADATA + "." + key, value));
        if (traceContext.getVersion() != null) {
            span.setAttribute(LangfuseAttributes.VERSION, traceContext.getVersion());
        }
        if (traceContext.getRelease() != null) {
            span.setAttribute(LangfuseAttributes.RELEASE, traceContext.getRelease());
        }
    }

    /**
     * Applies the current OTel or legacy Langfuse request metadata directly to a span.
     *
     * @param span destination span
     * @throws IllegalArgumentException if {@code span} is {@code null}
     */
    public static void applyTo(Span span) {
        applyTo(span, current());
    }

    /**
     * Applies Langfuse metadata stored in an explicit OpenTelemetry parent context.
     *
     * @param span destination span
     * @param parentContext context whose metadata should be applied; {@code null} is ignored
     * @throws IllegalArgumentException if {@code span} is {@code null}
     */
    public static void applyFrom(Span span, Context parentContext) {
        applyTo(span, from(parentContext));
    }

    static void applyTo(ReadWriteSpan span, LangfuseTraceContext traceContext) {
        if (traceContext == null) return;
        if (traceContext.getUserId() != null) {
            span.setAttribute(LangfuseAttributes.TRACE_USER_ID, traceContext.getUserId());
        }
        if (traceContext.getSessionId() != null) {
            span.setAttribute(LangfuseAttributes.TRACE_SESSION_ID, traceContext.getSessionId());
        }
        if (!traceContext.getTags().isEmpty()) {
            span.setAttribute(AttributeKey.stringArrayKey(LangfuseAttributes.TRACE_TAGS), traceContext.getTags());
        }
        if (traceContext.getEnvironment() != null) {
            span.setAttribute(LangfuseAttributes.ENVIRONMENT, traceContext.getEnvironment());
        }
        if (traceContext.getTraceName() != null) {
            span.setAttribute(LangfuseAttributes.TRACE_NAME, traceContext.getTraceName());
        }
        traceContext.getMetadata().forEach((key, value) ->
                span.setAttribute(LangfuseAttributes.TRACE_METADATA + "." + key, value));
        if (traceContext.getVersion() != null) {
            span.setAttribute(LangfuseAttributes.VERSION, traceContext.getVersion());
        }
        if (traceContext.getRelease() != null) {
            span.setAttribute(LangfuseAttributes.RELEASE, traceContext.getRelease());
        }
    }

    private static void setLocal(LangfuseTraceContext traceContext) {
        restore(USER_ID, traceContext.getUserId());
        restore(SESSION_ID, traceContext.getSessionId());
        restore(TAGS, traceContext.getTags().isEmpty() ? null : traceContext.getTags());
        restore(ENVIRONMENT, traceContext.getEnvironment());
    }

    private static List<String> getLocalTags() {
        List<String> tags = TAGS.get();
        return tags == null ? Collections.emptyList() : tags;
    }

    private static void restoreLegacy(String userId, String sessionId, List<String> tags, String environment,
                                      ManagedScope managedScope) {
        restore(USER_ID, userId);
        restore(SESSION_ID, sessionId);
        restore(TAGS, tags);
        restore(ENVIRONMENT, environment);
        restore(MANAGED_SCOPE, managedScope);
    }

    private static boolean legacyMutationAllowed() {
        LangfuseTraceState traceState = traceStateFrom(Context.current());
        if (traceState != null) return traceState.isLegacyMutationAllowed();
        return ownsThreadLocals(storedValue(Context.current()));
    }

    private static boolean ownsThreadLocals(Object stored) {
        // Two nulls preserve standalone setters. Otherwise only the installing scope
        // and its OTel descendants may access these values.
        return stored == MANAGED_SCOPE.get();
    }

    private static Object storedValue(Context context) {
        return context == null ? null : context.get(OTEL_CONTEXT_KEY);
    }

    private static <T> void restore(ThreadLocal<T> holder, T value) {
        if (value == null) holder.remove();
        else holder.set(value);
    }
}
