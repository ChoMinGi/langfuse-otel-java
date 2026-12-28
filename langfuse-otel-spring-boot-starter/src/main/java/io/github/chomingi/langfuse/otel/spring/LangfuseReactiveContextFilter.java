package io.github.chomingi.langfuse.otel.spring;

import io.github.chomingi.langfuse.otel.LangfuseContext;
import io.github.chomingi.langfuse.otel.LangfuseTraceContext;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/**
 * Populates Reactor context without resolving a session or a lazy principal.
 * When capture is enabled, an earlier filter may supply non-blank string
 * attributes derived from trusted application state.
 */
@Order(Ordered.LOWEST_PRECEDENCE - 100)
public class LangfuseReactiveContextFilter implements WebFilter {

    /** Exchange attribute for an application-provided telemetry user ID. */
    public static final String USER_ID_ATTRIBUTE = LangfuseReactiveContextFilter.class.getName() + ".userId";

    /** Exchange attribute for a non-secret correlation ID. Never use a session credential. */
    public static final String SESSION_ID_ATTRIBUTE = LangfuseReactiveContextFilter.class.getName() + ".sessionId";

    private final LangfuseOtelProperties properties;

    /**
     * Creates a filter using the configured request-context capture policy.
     *
     * @param properties starter configuration
     */
    public LangfuseReactiveContextFilter(LangfuseOtelProperties properties) {
        this.properties = properties;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        return Mono.defer(() -> {
            LangfuseTraceContext.Builder builder = LangfuseTraceContext.builder()
                    .environment(properties.getEnvironment());
            LangfuseOtelProperties.RequestContext capture = properties.getContext();
            if (capture.isCaptureUserId()
                    && exchange.getAttribute(USER_ID_ATTRIBUTE) instanceof String userId && !userId.isBlank()) {
                builder.userId(userId);
            }
            if (capture.isCaptureSessionId()
                    && exchange.getAttribute(SESSION_ID_ATTRIBUTE) instanceof String sessionId && !sessionId.isBlank()) {
                builder.sessionId(sessionId);
            }

            LangfuseTraceContext traceContext = builder.build();
            return chain.filter(exchange)
                    .contextWrite(context -> context.put(LangfuseContext.reactorContextKey(), traceContext));
        });
    }
}
