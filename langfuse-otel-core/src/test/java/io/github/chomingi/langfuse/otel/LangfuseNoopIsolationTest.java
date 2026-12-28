package io.github.chomingi.langfuse.otel;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.junit5.OpenTelemetryExtension;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import static io.opentelemetry.api.common.AttributeKey.stringArrayKey;
import static io.opentelemetry.api.common.AttributeKey.stringKey;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LangfuseNoopIsolationTest {

    @RegisterExtension
    static final OpenTelemetryExtension otel = OpenTelemetryExtension.create();

    private final LangfuseOtel active = LangfuseOtel.externalBuilder(otel.getOpenTelemetry()).build();

    @Test
    void noopCallbackCannotChangeLiveChildrenDuringOrAfterTheCallback() {
        try (LangfuseOtel disabled = LangfuseOtel.builder().build();
             LangfuseTrace root = active.trace("root")) {
            assertThat(disabled.isNoop()).isTrue();
            root.userId("user").sessionId("session").tags("original").metadata("tenant", "a")
                    .version("v1").release("r1").environment("prod");

            disabled.trace("disabled", trace -> {
                trace.userId("other").sessionId("other").tags("changed").metadata("tenant", "b")
                        .version("v2").release("r2").environment("dev");
                root.generation("during", generation -> {});
            });
            root.generation("after", generation -> {});
        }

        assertThat(otel.getSpans()).extracting(SpanData::getName).containsExactly("during", "after", "root");
        assertThat(otel.getSpans()).allSatisfy(span -> {
            var attributes = span.getAttributes();
            assertThat(attributes.get(stringKey(LangfuseAttributes.TRACE_NAME))).isEqualTo("root");
            assertThat(attributes.get(stringKey(LangfuseAttributes.TRACE_USER_ID))).isEqualTo("user");
            assertThat(attributes.get(stringKey(LangfuseAttributes.TRACE_SESSION_ID))).isEqualTo("session");
            assertThat(attributes.get(stringArrayKey(LangfuseAttributes.TRACE_TAGS))).containsExactly("original");
            assertThat(attributes.get(stringKey(LangfuseAttributes.TRACE_METADATA + ".tenant"))).isEqualTo("a");
            assertThat(attributes.get(stringKey(LangfuseAttributes.VERSION))).isEqualTo("v1");
            assertThat(attributes.get(stringKey(LangfuseAttributes.RELEASE))).isEqualTo("r1");
            assertThat(attributes.get(stringKey(LangfuseAttributes.ENVIRONMENT))).isEqualTo("prod");
        });
    }

    @Test
    void directNoopTraceLeavesRealNestedUpdatesVisibleToTheParent() {
        try (LangfuseOtel disabled = LangfuseOtel.builder()
                     .publicKey("pk-test").secretKey("sk-test").host("invalid-endpoint").build();
             LangfuseTrace root = active.trace("root")) {
            assertThat(disabled.getStatus().getNoopReason())
                    .isEqualTo(LangfuseOtelStatus.NoopReason.INITIALIZATION_FAILURE);
            root.userId("original").sessionId("session");
            try (LangfuseTrace trace = disabled.trace("disabled")) {
                trace.userId("other").sessionId("other");
                assertThat(LangfuseContext.getUserId()).isEqualTo("original");
                active.trace("nested", nested -> nested.userId("updated"));
            }
            assertThat(Span.current()).isSameAs(root.getSpan());
            assertThat(LangfuseContext.getUserId()).isEqualTo("updated");
            assertThat(LangfuseContext.getSessionId()).isEqualTo("session");
            root.generation("after", generation -> {});
        }

        assertThat(otel.getSpans()).extracting(SpanData::getName).containsExactly("nested", "after", "root");
        SpanData root = otel.getSpans().get(2);
        assertThat(otel.getSpans().subList(0, 2)).allSatisfy(child -> {
            assertThat(child.getParentSpanId()).isEqualTo(root.getSpanId());
            assertThat(child.getAttributes().get(stringKey(LangfuseAttributes.TRACE_USER_ID))).isEqualTo("updated");
            assertThat(child.getAttributes().get(stringKey(LangfuseAttributes.TRACE_SESSION_ID))).isEqualTo("session");
        });
    }

    @Test
    void noopFailurePreservesTheExceptionAndRestoresTheActiveContext() {
        Context before = Context.current();
        try (LangfuseOtel disabled = LangfuseOtel.builder().build();
             LangfuseTrace root = active.trace("root")) {
            root.userId("original").sessionId("session");
            Context parent = Context.current();
            RuntimeException failure = new IllegalStateException("failed callback");
            assertThatThrownBy(() -> disabled.trace("disabled", trace -> {
                trace.userId("other").sessionId("other");
                throw failure;
            })).isSameAs(failure);

            assertThat(Context.current()).isSameAs(parent);
            assertThat(LangfuseContext.getUserId()).isEqualTo("original");
            assertThat(LangfuseContext.getSessionId()).isEqualTo("session");
        }
        assertThat(Context.current()).isSameAs(before);
    }

    @Test
    void unsampledRealClientStillSharesTraceState() {
        SdkTracerProvider provider = SdkTracerProvider.builder().setSampler(Sampler.alwaysOff()).build();
        try (OpenTelemetrySdk sdk = OpenTelemetrySdk.builder().setTracerProvider(provider).build();
             LangfuseOtel unsampled = LangfuseOtel.externalBuilder(sdk).build();
             LangfuseTrace root = active.trace("root")) {
            assertThat(unsampled.isNoop()).isFalse();
            root.userId("original");
            unsampled.trace("unsampled", nested -> {
                assertThat(nested.getSpan().isRecording()).isFalse();
                nested.userId("updated").sessionId("session");
            });
            root.generation("after", generation -> {});
        }

        assertThat(otel.getSpans()).extracting(SpanData::getName).containsExactly("after", "root");
        var attributes = otel.getSpans().get(0).getAttributes();
        assertThat(attributes.get(stringKey(LangfuseAttributes.TRACE_USER_ID))).isEqualTo("updated");
        assertThat(attributes.get(stringKey(LangfuseAttributes.TRACE_SESSION_ID))).isEqualTo("session");
    }
}
