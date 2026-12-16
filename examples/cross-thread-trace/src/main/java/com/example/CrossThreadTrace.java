package com.example;

import io.github.chomingi.langfuse.otel.LangfuseObservation;
import io.github.chomingi.langfuse.otel.LangfuseOtel;
import io.github.chomingi.langfuse.otel.ObservationType;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Keeps one parent trace when the child work runs on another thread.
 *
 * <p>No Langfuse or model keys: spans go to a small in-memory exporter so the
 * parent link can be checked locally. Fixed strings only, no model call.
 */
public final class CrossThreadTrace {
    static final String INPUT = "fixed question";
    static final String OUTPUT = "fixed answer";

    private CrossThreadTrace() {}

    public static void main(String[] args) throws Exception {
        Result result = run();
        for (String suffix : new String[] {"success", "failed"}) {
            SpanData parent = spanNamed(result.spans, "cross-thread-parent-" + suffix);
            SpanData child = spanNamed(result.spans, "cross-thread-child-" + suffix);
            System.out.println(suffix + ": trace=" + parent.getTraceId()
                    + " parent=" + parent.getSpanId()
                    + " child=" + child.getSpanId()
                    + " child.parent=" + child.getParentSpanId()
                    + ("failed".equals(suffix) ? " status=ERROR" : ""));
        }
        System.out.println("Verified parent trace across threads (success + failure).");
    }

    static Result run() throws Exception {
        CollectingExporter exporter = new CollectingExporter();
        SdkTracerProvider provider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporter))
                .build();
        OpenTelemetrySdk sdk = OpenTelemetrySdk.builder().setTracerProvider(provider).build();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        boolean terminated;
        try (LangfuseOtel langfuse = LangfuseOtel.externalBuilder(sdk).build()) {
            runScenario(langfuse, executor, exporter, false);
            runScenario(langfuse, executor, exporter, true);
        } finally {
            executor.shutdown();
            terminated = executor.awaitTermination(5, TimeUnit.SECONDS);
            sdk.close();
        }
        if (!terminated) {
            throw new IllegalStateException("Executor did not shut down");
        }
        return new Result(exporter.spans(), terminated);
    }

    private static void runScenario(LangfuseOtel langfuse, ExecutorService executor,
                                    CollectingExporter exporter, boolean failTask) throws Exception {
        String suffix = failTask ? "failed" : "success";
        try (LangfuseObservation parent = langfuse
                .observation("cross-thread-parent-" + suffix, ObservationType.CHAIN)
                .parent(Context.root())
                .start()) {
            parent.input(INPUT);
            // Capture the Context, not a Scope: a scope belongs to the thread
            // that opened it, a Context can be handed to another thread.
            Context parentContext = parent.context();
            Future<String> child = executor.submit(() -> {
                try (LangfuseObservation observation = langfuse
                                .observation("cross-thread-child-" + suffix, ObservationType.TOOL)
                                .parent(parentContext)
                                .start();
                     Scope scope = observation.makeCurrent()) {
                    try {
                        observation.input(INPUT);
                        if (failTask) {
                            throw new IllegalStateException("fixed failure");
                        }
                        observation.output(OUTPUT);
                        return OUTPUT;
                    } catch (RuntimeException | Error failure) {
                        observation.fail(failure);
                        throw failure;
                    }
                }
            });
            try {
                parent.output(child.get(5, TimeUnit.SECONDS));
            } catch (ExecutionException failure) {
                parent.fail(failure.getCause());
                if (!failTask) {
                    throw failure;
                }
            }
        }
        verify(exporter.spans(), suffix, failTask);
    }

    private static void verify(List<SpanData> spans, String suffix, boolean failTask) {
        SpanData parent = spanNamed(spans, "cross-thread-parent-" + suffix);
        SpanData child = spanNamed(spans, "cross-thread-child-" + suffix);
        if (!parent.getTraceId().equals(child.getTraceId())) {
            throw new IllegalStateException(suffix + ": child is not in the parent trace");
        }
        if (!parent.getSpanId().equals(child.getParentSpanId())) {
            throw new IllegalStateException(suffix + ": child parent span ID does not match");
        }
        boolean childError = child.getStatus().getStatusCode() == StatusCode.ERROR;
        boolean parentError = parent.getStatus().getStatusCode() == StatusCode.ERROR;
        if (childError != failTask || parentError != failTask) {
            throw new IllegalStateException(suffix + ": unexpected span status");
        }
    }

    static SpanData spanNamed(List<SpanData> spans, String name) {
        for (SpanData span : spans) {
            if (name.equals(span.getName())) {
                return span;
            }
        }
        throw new IllegalStateException("Missing span: " + name);
    }

    static final class Result {
        final List<SpanData> spans;
        final boolean executorTerminated;

        Result(List<SpanData> spans, boolean executorTerminated) {
            this.spans = spans;
            this.executorTerminated = executorTerminated;
        }
    }

    // Just enough exporter for a local check, so the example does not need a
    // testing artifact as a compile dependency. A real application would use
    // its normal OTLP exporter (or LangfuseOtel.builder()) instead.
    private static final class CollectingExporter implements SpanExporter {
        private final List<SpanData> spans = new CopyOnWriteArrayList<>();

        @Override
        public CompletableResultCode export(Collection<SpanData> batch) {
            spans.addAll(batch);
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode flush() {
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode shutdown() {
            return CompletableResultCode.ofSuccess();
        }

        List<SpanData> spans() {
            return new ArrayList<>(spans);
        }
    }
}
