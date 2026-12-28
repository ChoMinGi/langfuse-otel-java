package io.github.chomingi.langfuse.otel;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.trace.TracerProvider;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static io.github.chomingi.langfuse.otel.LangfuseOtelStatus.ShutdownState;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class LangfuseOtelOwnershipTest {

    private SdkTracerProvider externalTracerProvider;

    @AfterEach
    void shutDownExternalProvider() {
        if (externalTracerProvider != null) {
            externalTracerProvider.shutdown();
        }
    }

    @Test
    void externalBuilderUsesApplicationProvidedOpenTelemetryWithoutKeys() {
        InMemorySpanExporter exporter = InMemorySpanExporter.create();
        OpenTelemetry externalOpenTelemetry = externalOpenTelemetry(exporter);

        try (LangfuseOtel langfuse = LangfuseOtel.externalBuilder(externalOpenTelemetry).build()) {
            assertThat(langfuse.isNoop()).isFalse();
            assertThat(langfuse.getOpenTelemetryOwnership())
                    .isEqualTo(LangfuseOtel.OpenTelemetryOwnership.EXTERNAL);
            assertThat(langfuse.ownsOpenTelemetry()).isFalse();

            langfuse.trace("external-trace", trace -> {});
        }

        assertThat(exporter.getFinishedSpanItems())
                .extracting(span -> span.getName())
                .containsExactly("external-trace");
    }

    @Test
    void closeAndFlushDoNotOwnOrShutdownExternalOpenTelemetry() {
        InMemorySpanExporter exporter = InMemorySpanExporter.create();
        OpenTelemetry externalOpenTelemetry = externalOpenTelemetry(exporter);
        LangfuseOtel langfuse = LangfuseOtel.externalBuilder(externalOpenTelemetry).build();

        langfuse.flush();
        langfuse.close();
        langfuse.flush();
        assertThat(langfuse.getStatus().getFlushState()).isEqualTo(LangfuseOtelStatus.FlushState.NOT_MANAGED);

        assertThat(langfuse.getStatus().getShutdownState()).isEqualTo(ShutdownState.NOT_MANAGED);
        Tracer applicationTracer = externalOpenTelemetry.getTracer("application-after-langfuse-close");
        applicationTracer.spanBuilder("application-span").startSpan().end();

        assertThat(exporter.getFinishedSpanItems())
                .extracting(span -> span.getName())
                .containsExactly("application-span");
    }

    @Test
    void flushAfterCloseReturnsPromptlyAndKeepsTheLastRealOutcome() {
        LangfuseOtel client = LangfuseOtel.builder()
                .publicKey("pk-test").secretKey("sk-test")
                .host("https://localhost:1").failSafe(false).build();
        try (client) {
            client.flush();
            assertThat(client.getStatus().getFlushState()).isEqualTo(LangfuseOtelStatus.FlushState.SUCCEEDED);
        }

        assertTimeoutPreemptively(Duration.ofSeconds(3), client::flush);
        client.close();
        LangfuseOtelStatus status = client.getStatus();
        assertThat(status.getFlushState()).isEqualTo(LangfuseOtelStatus.FlushState.SUCCEEDED);
        assertThat(status.getShutdownState()).isEqualTo(ShutdownState.SUCCEEDED);
        assertThat(status.getFailedFlushCount()).isZero();
        assertThat(status.getTimedOutFlushCount()).isZero();
    }

    @Test
    void flushDoesNotStartOrWaitWhileShutdownIsPending() throws Exception {
        CountDownLatch shuttingDown = new CountDownLatch(1);
        CompletableResultCode release = new CompletableResultCode();
        SdkTracerProvider provider = SdkTracerProvider.builder()
                .addSpanProcessor(new LangfuseContextSpanProcessor() {
                    @Override public CompletableResultCode shutdown() {
                        shuttingDown.countDown();
                        return release;
                    }
                }).build();
        OpenTelemetrySdk sdk = OpenTelemetrySdk.builder().setTracerProvider(provider).build();
        LangfuseOtel client = new LangfuseOtel(provider, sdk, null, false);
        var worker = Executors.newSingleThreadExecutor();
        try {
            var close = worker.submit(client::close);
            assertThat(shuttingDown.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(client.getStatus().getShutdownState()).isEqualTo(ShutdownState.IN_PROGRESS);
            assertTimeoutPreemptively(Duration.ofSeconds(3), client::close);
            assertThat(client.getStatus().getShutdownState()).isEqualTo(ShutdownState.IN_PROGRESS);
            assertTimeoutPreemptively(Duration.ofSeconds(3), client::flush);
            assertThat(client.getStatus().getFlushState()).isEqualTo(LangfuseOtelStatus.FlushState.NOT_REQUESTED);
            release.succeed();
            close.get(5, TimeUnit.SECONDS);
            assertThat(client.getStatus().getShutdownState()).isEqualTo(ShutdownState.SUCCEEDED);
        } finally {
            release.succeed();
            worker.shutdownNow();
            client.close();
        }
    }

    @Test
    void failedShutdownDoesNotInventAnExplicitFlushOrChangeOnRepeatedClose() {
        LangfuseOtel client = owned(CompletableResultCode::ofFailure);
        assertThat(client.getStatus().getShutdownState()).isEqualTo(ShutdownState.NOT_REQUESTED);
        client.close();
        client.close();
        client.flush();
        assertThat(client.getStatus().getShutdownState()).isEqualTo(ShutdownState.FAILED);
        assertThat(client.getStatus().getFlushState()).isEqualTo(LangfuseOtelStatus.FlushState.NOT_REQUESTED);
        assertThat(client.getStatus().getFailedFlushCount()).isZero();
    }

    @Test
    void timeoutIsFinalEvenWhenTheProviderLaterSucceeds() {
        CompletableResultCode pending = new CompletableResultCode();
        LangfuseOtel client = owned(() -> pending);
        client.closeOwnedProvider(0, TimeUnit.NANOSECONDS);
        assertThat(client.getStatus().getShutdownState()).isEqualTo(ShutdownState.TIMED_OUT);
        pending.succeed();
        client.close();
        assertThat(client.getStatus().getShutdownState()).isEqualTo(ShutdownState.TIMED_OUT);
        assertThat(client.getStatus().getTimedOutFlushCount()).isZero();
    }

    @Test
    void shutdownExceptionIsReportedAndPropagatedOnlyOnTheFirstCall() {
        IllegalStateException failure = new IllegalStateException("synthetic");
        LangfuseOtel client = owned(() -> { throw failure; });
        assertThatThrownBy(client::close).isSameAs(failure);
        client.close();
        assertThat(client.getStatus().getShutdownState()).isEqualTo(ShutdownState.FAILED);
    }

    @Test
    void interruptedShutdownWaitIsFailedWithoutClearingTheInterrupt() {
        CompletableResultCode pending = new CompletableResultCode();
        LangfuseOtel client = owned(() -> pending);
        try {
            Thread.currentThread().interrupt();
            client.closeOwnedProvider(1, TimeUnit.SECONDS);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            assertThat(client.getStatus().getShutdownState()).isEqualTo(ShutdownState.FAILED);
        } finally {
            Thread.interrupted();
            pending.succeed();
        }
    }

    @Test
    void closingNoopDoesNotClaimShutdownSuccess() {
        LangfuseOtel client = LangfuseOtel.builder().build();
        client.close();
        assertThat(client.getStatus().getShutdownState()).isEqualTo(ShutdownState.NOT_MANAGED);
    }

    private static LangfuseOtel owned(Supplier<CompletableResultCode> shutdown) {
        var provider = SdkTracerProvider.builder().addSpanProcessor(new LangfuseContextSpanProcessor() {
            @Override public CompletableResultCode shutdown() {
                return shutdown.get();
            }
        }).build();
        return new LangfuseOtel(provider, OpenTelemetrySdk.builder().setTracerProvider(provider).build(), null, false);
    }

    @Test
    void existingBuilderRemainsStandaloneAndOwnsItsSdk() {
        try (LangfuseOtel langfuse = LangfuseOtel.builder()
                .publicKey("pk-test")
                .secretKey("sk-test")
                .build()) {
            assertThat(langfuse.isNoop()).isFalse();
            assertThat(langfuse.getOpenTelemetryOwnership())
                    .isEqualTo(LangfuseOtel.OpenTelemetryOwnership.OWNED);
            assertThat(langfuse.ownsOpenTelemetry()).isTrue();
        }
    }

    @Test
    void missingKeysRemainNoopWithoutOwnedSdk() {
        try (LangfuseOtel langfuse = LangfuseOtel.builder().build()) {
            assertThat(langfuse.isNoop()).isTrue();
            assertThat(langfuse.getOpenTelemetryOwnership())
                    .isEqualTo(LangfuseOtel.OpenTelemetryOwnership.NONE);
            assertThat(langfuse.ownsOpenTelemetry()).isFalse();
            langfuse.flush();
            assertThat(langfuse.getStatus().getFlushState()).isEqualTo(LangfuseOtelStatus.FlushState.NOT_MANAGED);
        }
    }

    @Test
    void externalBuilderHonorsFailSafeWhenTracerInitializationFails() {
        try (LangfuseOtel langfuse = LangfuseOtel.externalBuilder(throwingOpenTelemetry()).build()) {
            assertThat(langfuse.isNoop()).isTrue();
            assertThat(langfuse.getOpenTelemetryOwnership())
                    .isEqualTo(LangfuseOtel.OpenTelemetryOwnership.NONE);
            assertThat(langfuse.ownsOpenTelemetry()).isFalse();
        }
    }

    @Test
    void externalBuilderCanOptIntoStrictTracerInitialization() {
        assertThatThrownBy(() -> LangfuseOtel.externalBuilder(throwingOpenTelemetry())
                .failSafe(false)
                .build())
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("external tracer initialization failed");
    }

    private OpenTelemetry externalOpenTelemetry(InMemorySpanExporter exporter) {
        externalTracerProvider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporter))
                .build();
        return OpenTelemetrySdk.builder()
                .setTracerProvider(externalTracerProvider)
                .build();
    }

    private static OpenTelemetry throwingOpenTelemetry() {
        return new OpenTelemetry() {
            @Override
            public TracerProvider getTracerProvider() {
                return TracerProvider.noop();
            }

            @Override
            public ContextPropagators getPropagators() {
                return ContextPropagators.noop();
            }

            @Override
            public Tracer getTracer(String instrumentationScopeName, String instrumentationScopeVersion) {
                throw new IllegalStateException("external tracer initialization failed");
            }
        };
    }
}
