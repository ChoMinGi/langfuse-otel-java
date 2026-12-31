package io.github.chomingi.langfuse.otel;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

class LangfuseTagSnapshotTest {

    @AfterEach
    void clearContext() {
        LangfuseContext.clear();
    }

    @Test
    void batchedRootsAndChildrenKeepTheTagsPassedToEachTrace() {
        InMemorySpanExporter exporter = InMemorySpanExporter.create();
        BatchSpanProcessor batch = BatchSpanProcessor.builder(exporter)
                .setScheduleDelay(1, TimeUnit.MINUTES)
                .build();
        SdkTracerProvider provider = SdkTracerProvider.builder().addSpanProcessor(batch).build();
        try (OpenTelemetrySdk sdk = OpenTelemetrySdk.builder().setTracerProvider(provider).build();
             LangfuseOtel client = LangfuseOtel.externalBuilder(sdk).build()) {
            String[] tags = {"shared", "first"};
            client.trace("root-1", trace -> {
                trace.tags(tags);
                tags[1] = "changed-before-child";
                trace.span("child-1", child -> {});
            });
            tags[1] = "second";
            client.trace("root-2", trace -> {
                trace.tags(tags);
                trace.span("child-2", child -> {});
            });
            tags[1] = "changed-before-export";

            assertThat(provider.forceFlush().join(5, TimeUnit.SECONDS).isSuccess()).isTrue();
            AttributeKey<List<String>> key = AttributeKey.stringArrayKey(LangfuseAttributes.TRACE_TAGS);
            assertThat(exporter.getFinishedSpanItems())
                    .extracting(SpanData::getName, span -> span.getAttributes().get(key))
                    .containsExactlyInAnyOrder(
                            tuple("root-1", List.of("shared", "first")),
                            tuple("child-1", List.of("shared", "first")),
                            tuple("root-2", List.of("shared", "second")),
                            tuple("child-2", List.of("shared", "second")));
        }
    }

    @Test
    void standaloneContextDoesNotExposeMutableTags() {
        String[] tags = {"original"};
        LangfuseContext.setTags(tags);
        tags[0] = "replacement";

        assertThat(LangfuseContext.getTags()).containsExactly("original");
        assertThatThrownBy(() -> LangfuseContext.getTags().set(0, "overwrite"))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThat(LangfuseContext.current().getTags()).containsExactly("original");
    }

    @Test
    void managedOverrideAndRestoredContextKeepSeparateSnapshots() {
        String[] tags = {"outer"};
        LangfuseContext.setTags(tags);
        try (Scope ignored = LangfuseContext.makeCurrent(LangfuseTraceContext.builder().build())) {
            tags[0] = "inner";
            LangfuseContext.setTags(tags);
            tags[0] = "next";
            assertThat(LangfuseContext.current().getTags()).containsExactly("inner");
        }
        assertThat(LangfuseContext.getTags()).containsExactly("outer");
    }
}
