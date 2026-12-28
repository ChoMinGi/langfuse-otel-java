package io.github.chomingi.langfuse.otel;

import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;

import static io.opentelemetry.api.common.AttributeKey.stringArrayKey;
import static io.opentelemetry.api.common.AttributeKey.stringKey;
import static org.assertj.core.api.Assertions.assertThat;

class LangfuseRequestIsolationTest {

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void batchPreservesEachRequestAcrossNoopCallbacksAndClear(boolean withProcessor) {
        InMemorySpanExporter exporter = InMemorySpanExporter.create();
        var builder = SdkTracerProvider.builder();
        if (withProcessor) builder.addSpanProcessor(new LangfuseContextSpanProcessor());
        var batch = BatchSpanProcessor.builder(exporter).setScheduleDelay(1, TimeUnit.MINUTES).build();
        var provider = builder.addSpanProcessor(batch).build();
        var request = LangfuseTraceContext.builder().userId("alice").sessionId("s1")
                .tags("initial").environment("test").metadata("origin", "request").build();
        Context before = Context.current();
        try (OpenTelemetrySdk sdk = OpenTelemetrySdk.builder().setTracerProvider(provider).build();
             LangfuseOtel active = LangfuseOtel.externalBuilder(sdk).build();
             LangfuseOtel disabled = LangfuseOtel.builder().build()) {
            assertThat(disabled.isNoop()).isTrue();
            String[] tags = {"first"};
            try (Scope ignored = LangfuseContext.makeCurrent(request)) {
                LangfuseContext.setTags(tags);
                Context captured = Context.current();
                try (LangfuseTrace root = active.trace("root")) {
                    root.tags(tags);
                    tags[0] = "reused";
                    disabled.trace("disabled", noop -> {
                        noop.userId("other").sessionId("s2").tags("other").environment("dev");
                        Context.root().wrap(() -> {
                            active.observation("independent", ObservationType.SPAN).start().end();
                        }).run();
                        active.observation("child", ObservationType.SPAN).start().end();
                    });
                }
                assertThat(LangfuseContext.getTags()).containsExactly("first");
                var implicit = active.observation("cleared", ObservationType.SPAN);
                LangfuseContext.clear();
                implicit.start().end();
                active.observation("explicit", ObservationType.SPAN).parent(captured).start().end();
            }
            assertThat(Context.current()).isSameAs(before);
            assertThat(provider.forceFlush().join(5, TimeUnit.SECONDS).isSuccess()).isTrue();
            Map<String, SpanData> spans = exporter.getFinishedSpanItems().stream()
                    .collect(Collectors.toMap(SpanData::getName, Function.identity()));
            assertThat(spans).containsOnlyKeys("root", "child", "independent", "cleared", "explicit");
            SpanData root = spans.get("root");
            assertThat(spans.get("child").getParentSpanId()).isEqualTo(root.getSpanId());
            assertThat(spans.get("independent").getTraceId()).isNotEqualTo(root.getTraceId());
            assertRequest(root, "first");
            assertRequest(spans.get("child"), "first");
            assertRequest(spans.get("explicit"), "initial");
            assertEmptyRouting(spans.get("independent"));
            assertEmptyRouting(spans.get("cleared"));
            var origin = stringKey(LangfuseAttributes.TRACE_METADATA + ".origin");
            assertThat(spans.get("independent").getAttributes().get(origin)).isNull();
            assertThat(spans.get("cleared").getAttributes().get(origin)).isEqualTo("request");
        }
    }

    private static void assertRequest(SpanData span, String tag) {
        var attributes = span.getAttributes();
        assertThat(attributes.get(stringKey(LangfuseAttributes.TRACE_USER_ID))).isEqualTo("alice");
        assertThat(attributes.get(stringKey(LangfuseAttributes.TRACE_SESSION_ID))).isEqualTo("s1");
        assertThat(attributes.get(stringArrayKey(LangfuseAttributes.TRACE_TAGS))).containsExactly(tag);
        assertThat(attributes.get(stringKey(LangfuseAttributes.ENVIRONMENT))).isEqualTo("test");
    }

    private static void assertEmptyRouting(SpanData span) {
        var attributes = span.getAttributes();
        assertThat(attributes.get(stringKey(LangfuseAttributes.TRACE_USER_ID))).isNull();
        assertThat(attributes.get(stringKey(LangfuseAttributes.TRACE_SESSION_ID))).isNull();
        assertThat(attributes.get(stringArrayKey(LangfuseAttributes.TRACE_TAGS))).isNull();
        assertThat(attributes.get(stringKey(LangfuseAttributes.ENVIRONMENT))).isNull();
    }
}
