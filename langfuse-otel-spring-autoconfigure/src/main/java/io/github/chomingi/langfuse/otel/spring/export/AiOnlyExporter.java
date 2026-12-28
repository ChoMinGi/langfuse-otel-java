package io.github.chomingi.langfuse.otel.spring.export;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.AttributesBuilder;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.common.InstrumentationLibraryInfo;
import io.opentelemetry.sdk.common.InstrumentationScopeInfo;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.data.EventData;
import io.opentelemetry.sdk.trace.data.LinkData;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.data.StatusData;
import io.opentelemetry.sdk.trace.export.SpanExporter;

import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * Sends a detached, allowlisted view to the additional destination. No host span, context,
 * resource or event is kept between batches. Only missing local parent IDs and their first
 * observation time are retained, up to the configured capacity and matching deadline.
 */
final class AiOnlyExporter implements SpanExporter {
    private static final String OPERATION = "gen_ai.operation.name";
    private static final String TYPE = "langfuse.observation.type";
    private static final List<String> MODEL_KEYS = List.of("gen_ai.request.model", "gen_ai.response.model");
    private static final Set<String> GENERATIONS = Set.of(
            "chat", "generate_content", "text_completion", "completion", "generate_text", "image", "image_generation");
    private static final InstrumentationScopeInfo SCOPE = InstrumentationScopeInfo.create("langfuse-otel-spring");

    private final SpanExporter delegate;
    private final Set<String> approvedModels;
    private final int maxParents;
    private final long ttlNanos;
    private final LongSupplier clock;
    private final LinkedHashMap<Id, Long> pending = new LinkedHashMap<>();
    private boolean closed;

    AiOnlyExporter(SpanExporter delegate, int maxParents, long ttlNanos, LongSupplier clock,
                   Set<String> approvedModels) {
        if (maxParents < 0 || ttlNanos < 0 || (maxParents > 0 && ttlNanos == 0)) {
            throw new IllegalArgumentException("Parent tracking requires nonnegative capacity and a positive active TTL");
        }
        this.delegate = Objects.requireNonNull(delegate);
        this.maxParents = maxParents;
        this.ttlNanos = ttlNanos;
        this.clock = Objects.requireNonNull(clock);
        this.approvedModels = Set.copyOf(approvedModels);
    }

    private record Id(String trace, String span) {
        static Id of(SpanContext context) {
            return new Id(context.getTraceId(), context.getSpanId());
        }
    }

    @Override
    public CompletableResultCode export(Collection<SpanData> batch) {
        var index = new LinkedHashMap<Id, SpanData>();
        for (SpanData span : batch) {
            SpanContext context = span.getSpanContext();
            if (context.isValid() && context.isSampled() && span.hasEnded()) {
                index.putIfAbsent(Id.of(context), span);
            }
        }
        Set<Id> keep;
        synchronized (pending) {
            if (closed) return CompletableResultCode.ofFailure();
            keep = select(index, clock.getAsLong());
        }
        if (keep.isEmpty()) return CompletableResultCode.ofSuccess();
        // Leave the lock before making copies or calling an external exporter.
        return delegate.export(index.entrySet().stream()
                .filter(entry -> keep.contains(entry.getKey()))
                .map(entry -> copy(entry.getValue())).toList());
    }

    private Set<Id> select(LinkedHashMap<Id, SpanData> index, long now) {
        // First-seen order is also expiry order. New siblings must not extend the deadline.
        var it = pending.entrySet().iterator();
        while (it.hasNext()) {
            if (now - it.next().getValue() < ttlNanos) break;
            it.remove();
        }
        // Resolve existing matches before inserts can evict an ID in this same batch.
        var roots = new HashSet<Id>();
        for (var id : index.keySet()) {
            if (pending.remove(id) != null) roots.add(id);
        }
        var keep = new HashSet<Id>();
        index.forEach((id, span) -> {
            if (!roots.contains(id) && operation(span.getAttributes()) == null) return;
            Id current = id;
            while (keep.add(current)) {
                SpanContext parent = index.get(current).getParentSpanContext();
                if (!parent.isValid() || parent.isRemote() || !parent.getTraceId().equals(id.trace())) break;
                current = Id.of(parent);
                if (!index.containsKey(current)) {
                    if (maxParents > 0) {
                        pending.putIfAbsent(current, now);
                        if (pending.size() > maxParents) pending.remove(pending.keySet().iterator().next());
                    }
                    break;
                }
            }
        });
        return keep;
    }

    private static String operation(Attributes source) {
        String op = source.get(AttributeKey.stringKey(OPERATION));
        if (op != null && (GENERATIONS.contains(op) || switch (op) {
            case "embedding", "embeddings", "execute_tool", "invoke_agent", "retrieval", "framework" -> true;
            default -> false;
        })) return op;
        // Explicit Core operations may have a type but no semantic-convention operation name.
        String type = source.get(AttributeKey.stringKey(TYPE));
        if (type == null) return null;
        return switch (type) {
            case "generation", "embedding", "tool", "agent", "retriever", "chain", "guardrail", "evaluator" -> type;
            default -> null;
        };
    }

    private SpanData copy(SpanData source) {
        Attributes raw = source.getAttributes();
        String op = operation(raw);
        AttributesBuilder attributes = Attributes.builder();
        if (op != null) {
            if (op.equals(raw.get(AttributeKey.stringKey(OPERATION)))) attributes.put(OPERATION, op);
            String type = switch (op) {
                case "execute_tool" -> "tool";
                case "embeddings" -> "embedding";
                case "invoke_agent" -> "agent";
                case "retrieval" -> "retriever";
                case "framework" -> "span";
                default -> GENERATIONS.contains(op) ? "generation" : op;
            };
            attributes.put(TYPE, type);
            if ("generation".equals(type) || "embedding".equals(type)) {
                for (String modelKey : MODEL_KEYS) {
                    String model = raw.get(AttributeKey.stringKey(modelKey));
                    if (model != null && !model.isBlank() && approvedModels.contains(model)) {
                        attributes.put(modelKey, model);
                    }
                }
                copyCount(raw, attributes, "input_tokens");
                copyCount(raw, attributes, "output_tokens");
                copyCount(raw, attributes, "total_tokens");
            }
        }
        SpanContext context = source.getSpanContext();
        SpanContext parent = source.getParentSpanContext();
        return new Snapshot(op == null ? "request" : op, source.getKind(), sanitize(context),
                context.getTraceId().equals(parent.getTraceId()) ? sanitize(parent) : SpanContext.getInvalid(),
                StatusData.create(source.getStatus().getStatusCode(), ""),
                source.getStartEpochNanos(), source.getEndEpochNanos(), source.hasEnded(), attributes.build());
    }

    private static void copyCount(Attributes raw, AttributesBuilder target, String suffix) {
        String key = "gen_ai.usage." + suffix;
        // Micrometer tags can be strings. LangChain4j can also emit unprefixed counts.
        for (String name : List.of(key, suffix)) {
            Long count = raw.get(AttributeKey.longKey(name));
            String text = raw.get(AttributeKey.stringKey(name));
            if (count == null && text == null) continue;
            if (count == null) {
                if (text.isEmpty() || text.length() > 19 || !text.chars().allMatch(c -> c >= '0' && c <= '9')) return;
                try {
                    count = Long.parseLong(text);
                } catch (NumberFormatException overflow) {
                    return;
                }
            }
            if (count >= 0) target.put(key, count.longValue());
            return;
        }
    }

    private static SpanContext sanitize(SpanContext ctx) {
        if (!ctx.isValid()) return SpanContext.getInvalid();
        if (ctx.isRemote()) {
            return SpanContext.createFromRemoteParent(ctx.getTraceId(), ctx.getSpanId(),
                    ctx.getTraceFlags(), TraceState.getDefault());
        }
        return SpanContext.create(ctx.getTraceId(), ctx.getSpanId(), ctx.getTraceFlags(), TraceState.getDefault());
    }

    // Never retain a reference to the unredacted input through a delegating wrapper.
    @SuppressWarnings("deprecation")
    private record Snapshot(String getName, SpanKind getKind, SpanContext getSpanContext,
            SpanContext getParentSpanContext, StatusData getStatus, long getStartEpochNanos,
            long getEndEpochNanos, boolean hasEnded, Attributes getAttributes) implements SpanData {
        @Override public List<EventData> getEvents() { return List.of(); }
        @Override public List<LinkData> getLinks() { return List.of(); }
        @Override public int getTotalRecordedEvents() { return 0; }
        @Override public int getTotalRecordedLinks() { return 0; }
        @Override public int getTotalAttributeCount() { return getAttributes.size(); }
        @Override public Resource getResource() { return Resource.empty(); }
        @Override public InstrumentationLibraryInfo getInstrumentationLibraryInfo() {
            return InstrumentationLibraryInfo.empty();
        }
        @Override public InstrumentationScopeInfo getInstrumentationScopeInfo() { return SCOPE; }
    }

    @Override public CompletableResultCode flush() { return delegate.flush(); }

    @Override
    public CompletableResultCode shutdown() {
        synchronized (pending) {
            if (closed) return CompletableResultCode.ofSuccess();
            closed = true;
            pending.clear();
        }
        return delegate.shutdown();
    }
}
