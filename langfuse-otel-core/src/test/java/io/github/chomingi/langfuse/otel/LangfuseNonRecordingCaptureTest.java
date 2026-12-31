package io.github.chomingi.langfuse.otel;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

class LangfuseNonRecordingCaptureTest {

    private final AtomicInteger callbacks = new AtomicInteger();
    private final InMemorySpanExporter exporter = InMemorySpanExporter.create();
    private final RuntimeException failure = new RuntimeException() {
        @Override public String getMessage() {
            callbacks.incrementAndGet();
            return "message";
        }

        @Override public StackTraceElement[] getStackTrace() {
            callbacks.incrementAndGet();
            return new StackTraceElement[0];
        }
    };

    private OpenTelemetrySdk sdk(Sampler sampler) {
        SdkTracerProvider provider = SdkTracerProvider.builder().setSampler(sampler)
                .addSpanProcessor(SimpleSpanProcessor.create(exporter)).build();
        return OpenTelemetrySdk.builder().setTracerProvider(provider).build();
    }

    private LangfuseOtel configured(LangfuseOtel.Builder builder) {
        return builder.contentCapturePolicy(ContentCapturePolicy.builder()
                        .captureInput(true).captureOutput(true)
                        .redactor((type, value) -> { callbacks.incrementAndGet(); return value; }).build())
                .exceptionCapturePolicy(ExceptionCapturePolicy.builder()
                        .captureMessage(true).captureStackTrace(true)
                        .redactor((type, value) -> { callbacks.incrementAndGet(); return value; }).build())
                .build();
    }

    @Test
    void droppedSpanSkipsCaptureAndStillTerminates() {
        try (OpenTelemetrySdk sdk = sdk(Sampler.alwaysOff());
             LangfuseOtel client = configured(LangfuseOtel.externalBuilder(sdk))) {
            verifySkipped(client);
            assertThat(exporter.getFinishedSpanItems()).isEmpty();
        }
    }

    @Test
    void noopClientSkipsCaptureAndStillTerminates() {
        try (LangfuseOtel client = configured(LangfuseOtel.builder())) {
            assertThat(client.isNoop()).isTrue();
            verifySkipped(client);
        }
    }

    @Test
    void captureChecksTheCurrentRecordingStateEvenWhenTheSpanWasEndedExternally() {
        try (OpenTelemetrySdk sdk = sdk(Sampler.alwaysOn());
             LangfuseOtel client = configured(LangfuseOtel.externalBuilder(sdk));
             LangfuseObservation observation = client.observation("recorded", ObservationType.SPAN).start()) {
            Span span = Span.fromContext(observation.context());
            assertThat(span.isRecording()).isTrue();
            client.recordValidatedContent(span, ContentCaptureType.OUTPUT, "text", value -> {
                callbacks.incrementAndGet();
                return true;
            });
            assertThat(callbacks.getAndSet(0)).isEqualTo(2);
            span.end();
            verifySkipped(client, observation);
            assertThat(exporter.getFinishedSpanItems()).hasSize(1);
        }
    }

    private void verifySkipped(LangfuseOtel client) {
        try (LangfuseObservation observation = client.observation("skipped", ObservationType.SPAN).start()) {
            verifySkipped(client, observation);
        }
    }

    private void verifySkipped(LangfuseOtel client, LangfuseObservation observation) {
        Span span = Span.fromContext(observation.context());
        assertThat(span.isRecording()).isFalse();
        client.recordInput(span, new Object() {
            @Override public String toString() {
                callbacks.incrementAndGet();
                return "input";
            }
        });
        client.recordOutput(span, "output");
        client.recordValidatedContent(span, ContentCaptureType.INPUT, "text", value -> {
            callbacks.incrementAndGet();
            return true;
        });
        client.recordException(span, failure);
        observation.input("input").output("output").fail(failure);
        assertThat(callbacks).hasValue(0);
        assertThatCode(() -> observation.fail(null)).doesNotThrowAnyException();
    }
}
