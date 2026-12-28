package io.github.chomingi.langfuse.otel.spring;

import io.github.chomingi.langfuse.otel.LangfuseContext;
import io.github.chomingi.langfuse.otel.LangfuseTraceContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.HttpCookie;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.ServerWebExchangeDecorator;
import org.springframework.web.server.WebFilterChain;
import org.springframework.web.server.WebSession;
import org.springframework.web.server.session.DefaultWebSessionManager;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.security.Principal;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class WebFluxSessionIsolationTest {
    private final AtomicInteger sessionReads = new AtomicInteger();
    private final DefaultWebSessionManager sessions = new DefaultWebSessionManager();
    private final LangfuseOtelProperties properties = new LangfuseOtelProperties();
    private final LangfuseReactiveContextFilter filter = new LangfuseReactiveContextFilter(properties);

    private MockServerWebExchange staleSession() {
        return MockServerWebExchange.builder(MockServerHttpRequest.get("/test")
                        .header("X-User-Id", "untrusted-user")
                        .header("X-Session-Id", "untrusted-session")
                        .cookie(new HttpCookie("SESSION", "stale-cookie")).build())
                .sessionManager(exchange -> sessions.getSession(exchange)
                        .doOnSubscribe(ignored -> sessionReads.incrementAndGet()))
                .build();
    }

    private LangfuseTraceContext complete(ServerWebExchange exchange) {
        AtomicReference<LangfuseTraceContext> context = new AtomicReference<>();
        WebFilterChain handler = request -> Mono.deferContextual(view -> {
            context.set(view.get(LangfuseContext.reactorContextKey()));
            return request.getResponse().setComplete();
        });
        StepVerifier.create(filter.filter(exchange, handler)).verifyComplete();
        assertThat(exchange.getResponse().isCommitted()).isTrue();
        return context.get();
    }

    @Test
    void sessionCaptureCannotExpireAnUnrelatedCookie() {
        properties.getContext().setCaptureSessionId(true);
        var exchange = staleSession();
        var context = complete(exchange);
        assertThat(exchange.getResponse().getCookies()).isEmpty();
        assertThat(sessionReads).hasValue(0);
        assertThat(context.getSessionId()).isNull();
    }

    @Test
    void userCaptureCannotTriggerSessionBackedAuthentication() {
        properties.getContext().setCaptureUserId(true);
        var original = staleSession();
        Mono<Principal> authentication = Mono.defer(() -> original.getSession().map(session -> () -> "user"));
        var exchange = original.mutate().principal(authentication).build();
        assertThat(complete(exchange).getUserId()).isNull();
        assertThat(sessionReads).hasValue(0);
        assertThat(exchange.getResponse().getCookies()).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void eachAttributeRequiresItsOwnOptIn(boolean captureUser, boolean captureSession) {
        properties.getContext().setCaptureUserId(captureUser);
        properties.getContext().setCaptureSessionId(captureSession);
        var exchange = new ServerWebExchangeDecorator(staleSession()) {
            @Override
            public Mono<WebSession> getSession() {
                throw new AssertionError("The filter requested a session");
            }

            @Override
            public <T extends Principal> Mono<T> getPrincipal() {
                throw new AssertionError("The filter requested authentication");
            }
        };
        exchange.getAttributes().put(LangfuseReactiveContextFilter.USER_ID_ATTRIBUTE, "account-1");
        exchange.getAttributes().put(LangfuseReactiveContextFilter.SESSION_ID_ATTRIBUTE, "conversation-1");

        var context = complete(exchange);
        assertThat(context.getUserId()).isEqualTo(captureUser ? "account-1" : null);
        assertThat(context.getSessionId()).isEqualTo(captureSession ? "conversation-1" : null);
        assertThat(exchange.getResponse().getCookies()).isEmpty();
    }

    @Test
    void invalidAttributesNeverFallBackToRequestData() {
        properties.getContext().setCaptureUserId(true);
        properties.getContext().setCaptureSessionId(true);
        for (Object invalid : new Object[] {"  ", new StringBuilder("not-a-string")}) {
            var exchange = staleSession();
            exchange.getAttributes().put(LangfuseReactiveContextFilter.USER_ID_ATTRIBUTE, invalid);
            exchange.getAttributes().put(LangfuseReactiveContextFilter.SESSION_ID_ATTRIBUTE, invalid);
            var context = complete(exchange);
            assertThat(context.getUserId()).isNull();
            assertThat(context.getSessionId()).isNull();
            assertThat(exchange.getResponse().getCookies()).isEmpty();
        }
        assertThat(sessionReads).hasValue(0);
    }

    @Test
    void applicationCanStartItsOwnSessionWithoutExportingItsCredential() {
        properties.getContext().setCaptureSessionId(true);
        var exchange = staleSession();
        AtomicReference<String> sessionId = new AtomicReference<>();
        WebFilterChain handler = request -> Mono.deferContextual(view -> {
            LangfuseTraceContext context = view.get(LangfuseContext.reactorContextKey());
            assertThat(context.getSessionId()).isNull();
            return request.getSession().doOnNext(session -> {
                session.start();
                sessionId.set(session.getId());
            }).then(Mono.defer(request.getResponse()::setComplete));
        });

        StepVerifier.create(filter.filter(exchange, handler)).verifyComplete();
        assertThat(sessionReads).hasValue(1);
        assertThat(sessionId.get()).isNotBlank();
        assertThat(exchange.getResponse().getCookies().getFirst("SESSION").getValue()).isEqualTo(sessionId.get());
    }

    @Test
    void cancellationAndErrorsRemainUnderApplicationControl() {
        properties.getContext().setCaptureSessionId(true);
        properties.getContext().setCaptureUserId(true);
        var exchange = staleSession();
        AtomicInteger cancellations = new AtomicInteger();
        StepVerifier.create(filter.filter(exchange, request -> Mono.<Void>never()
                        .doOnCancel(cancellations::incrementAndGet)))
                .thenCancel().verify();
        assertThat(cancellations).hasValue(1);
        var failure = new IllegalStateException("downstream");
        StepVerifier.create(filter.filter(exchange, request -> Mono.error(failure)))
                .expectErrorMatches(error -> error == failure).verify();
        assertThat(sessionReads).hasValue(0);
        assertThat(exchange.getResponse().isCommitted()).isFalse();
    }
}
