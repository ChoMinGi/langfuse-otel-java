package io.github.chomingi.langfuse.otel.spring.export;

import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.sdk.common.InstrumentationScopeInfo;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.testing.trace.TestSpanData;
import io.opentelemetry.sdk.trace.data.EventData;
import io.opentelemetry.sdk.trace.data.LinkData;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.data.StatusData;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import static io.opentelemetry.api.common.AttributeKey.longKey;
import static io.opentelemetry.api.common.AttributeKey.stringKey;
import static org.junit.jupiter.api.Assertions.*;

class AiOnlyExporterTest {
    private static final String A = "a".repeat(32);
    private static final String B = "b".repeat(32);
    private static final String PRIVATE = "private-fixture-sensitive";
    private static final String OP = "gen_ai.operation.name";
    private static final String TYPE = "langfuse.observation.type";
    private static final String INPUT = "gen_ai.usage.input_tokens";
    private static final String OUTPUT = "gen_ai.usage.output_tokens";
    private final InMemorySpanExporter target = InMemorySpanExporter.create();
    private final AiOnlyExporter exporter = new AiOnlyExporter(target, 0, 0, System::nanoTime, Set.of("gpt-4o-mini"));

    @Test
    void keepsSharedAntecedentsEvenOutOfOrderButDropsSiblingsAndOtherTraces() {
        var root = span(A, 1, 0, Attributes.empty());
        var parent = span(A, 2, 1, Attributes.empty());
        var db = span(A, 3, 1, Attributes.of(stringKey("gen_ai.conversation.id"), PRIVATE));
        var tool = span(A, 4, 2, Attributes.of(stringKey(OP), "execute_tool"));
        var model = span(A, 5, 2, Attributes.of(stringKey(OP), "chat"));
        var otherRoot = span(B, 1, 0, Attributes.empty());
        assertTrue(exporter.export(List.of(otherRoot, tool, db, model, parent, root)).isSuccess());
        var sent = target.getFinishedSpanItems();
        assertEquals(List.of(tool, model, parent, root).stream().map(SpanData::getSpanId).toList(),
                sent.stream().map(SpanData::getSpanId).toList());
        assertTrue(sent.stream().allMatch(s -> A.equals(s.getTraceId())));
        assertEquals("tool", sent.get(0).getAttributes().get(stringKey(TYPE)));
        assertEquals("generation", sent.get(1).getAttributes().get(stringKey(TYPE)));
        assertEquals(parent.getSpanId(), sent.get(0).getParentSpanId());
        assertEquals(root.getSpanId(), sent.get(2).getParentSpanId());
        assertTrue(sent.get(2).getAttributes().isEmpty());
    }

    @Test
    void excludesFreeTextAndPreservesIdsTimingStatusAndOriginalData() {
        var original = span(A, 2, 1, Attributes.builder()
                .put(OP, "chat").put("gen_ai.request.model", "gpt-4o-mini")
                .put("gen_ai.response.model", PRIVATE).put("gen_ai.input.messages", PRIVATE)
                .put("langfuse.trace.input", PRIVATE).put("spring.ai.tool.definition.schema", PRIVATE)
                .put("gen_ai.usage.total_tokens", "8").put(INPUT, 5L).put(OUTPUT, "3").build());
        assertTrue(exporter.export(List.of(original)).isSuccess());
        var copy = target.getFinishedSpanItems().get(0);
        assertNotSame(original, copy);
        assertEquals(original.getSpanId(), copy.getSpanId());
        assertEquals(original.getParentSpanId(), copy.getParentSpanId());
        assertEquals(original.getStartEpochNanos(), copy.getStartEpochNanos());
        assertEquals(original.getEndEpochNanos(), copy.getEndEpochNanos());
        assertEquals(StatusCode.ERROR, copy.getStatus().getStatusCode());
        assertEquals("", copy.getStatus().getDescription());
        assertTrue(copy.getSpanContext().getTraceState().isEmpty());
        assertTrue(copy.getParentSpanContext().getTraceState().isEmpty());
        assertTrue(copy.getEvents().isEmpty());
        assertTrue(copy.getLinks().isEmpty());
        assertTrue(copy.getResource().getAttributes().isEmpty());
        assertFalse(copy.getInstrumentationScopeInfo().getName().contains(PRIVATE));
        assertFalse(copy.toString().contains(PRIVATE));
        assertEquals(Attributes.builder().put(OP, "chat").put(TYPE, "generation")
                .put("gen_ai.request.model", "gpt-4o-mini").put(INPUT, 5L).put(OUTPUT, 3L)
                .put("gen_ai.usage.total_tokens", 8L).build(), copy.getAttributes());
        assertEquals(PRIVATE, original.getStatus().getDescription());
        assertEquals(PRIVATE, original.getName());
        assertEquals(PRIVATE, original.getAttributes().get(stringKey("gen_ai.input.messages")));
        assertEquals(1, original.getEvents().size());
        assertNull(original.getAttributes().get(stringKey(TYPE)));
    }

    @Test
    void langChainTagsAreNumbersAndAbsentCountsStayAbsent() {
        var original = span(A, 1, 0, Attributes.builder().put(OP, "chat")
                .put("input_tokens", "4").put("output_tokens", "0").build());
        assertTrue(exporter.export(List.of(original)).isSuccess());
        var attrs = target.getFinishedSpanItems().get(0).getAttributes();
        assertEquals(4L, attrs.get(longKey(INPUT)).longValue());
        assertEquals(0L, attrs.get(longKey(OUTPUT)).longValue());
        assertNull(attrs.get(longKey("gen_ai.usage.total_tokens")));
        assertNull(attrs.get(stringKey("input_tokens")));
    }

    @Test
    void doesNotSilentlySubstituteForMalformedCanonicalValues() {
        var model = span(A, 1, 0, Attributes.builder().put(OP, "chat")
                .put(INPUT, "9999999999999999999").put("input_tokens", "4")
                .put(OUTPUT, -1L).put("gen_ai.usage.total_tokens", PRIVATE).build());
        assertTrue(exporter.export(List.of(model)).isSuccess());
        assertEquals(Attributes.builder().put(OP, "chat").put(TYPE, "generation").build(),
                target.getFinishedSpanItems().get(0).getAttributes());
    }

    @Test
    void noCrossBatchRecoveryOrConversationIdOnlyInclusion() {
        var orphan = span(A, 2, 1, Attributes.of(stringKey(OP), "chat"));
        var root = span(A, 1, 0, Attributes.of(stringKey("gen_ai.conversation.id"), PRIVATE));
        assertTrue(exporter.export(List.of(orphan)).isSuccess());
        assertTrue(exporter.export(List.of(root)).isSuccess());
        assertTrue(exporter.flush().isSuccess());
        assertEquals(1, target.getFinishedSpanItems().size());
        assertEquals(root.getSpanId(), target.getFinishedSpanItems().get(0).getParentSpanId());
        assertTrue(exporter.shutdown().isSuccess());
        assertFalse(exporter.export(List.of(orphan)).isSuccess());
    }

    @Test
    void followsOnlyTheMatchingTraceAndResolvesEachAncestorOnce() {
        var limited = new AiOnlyExporter(target, 3, 60, () -> 0, Set.of());
        var child = span(A, 3, 2, Attributes.of(stringKey(OP), "chat"));
        var sibling = span(A, 4, 2, Attributes.of(stringKey(OP), "chat"));
        var parent = span(A, 2, 1, Attributes.empty());
        var root = span(A, 1, 0, Attributes.empty());
        limited.export(List.of(child, sibling));
        limited.export(List.of(span(B, 2, 1, Attributes.empty()), parent));
        limited.export(List.of(parent, root));
        assertEquals(List.of(child, sibling, parent, root).stream().map(SpanData::getSpanId).toList(),
                target.getFinishedSpanItems().stream().map(SpanData::getSpanId).toList());
        assertTrue(target.getFinishedSpanItems().stream().allMatch(s -> A.equals(s.getTraceId())));
    }

    @Test
    void oldestUnresolvedIdEvictedAndTtlIsAnUpperBoundOnMatching() {
        var time = new AtomicLong();
        var limited = new AiOnlyExporter(target, 1, 60, time::get, Set.of());
        var chat = Attributes.of(stringKey(OP), "chat");
        limited.export(List.of(span(A, 11, 1, chat), span(A, 12, 2, chat)));
        time.set(59);
        limited.export(List.of(span(A, 1, 0, Attributes.empty()), span(A, 2, 0, Attributes.empty())));
        var sent = target.getFinishedSpanItems();
        assertEquals(3, sent.size());
        assertEquals(context(A, 2).getSpanId(), sent.get(2).getSpanId());
        limited.export(List.of(span(A, 13, 3, chat)));
        time.addAndGet(60);
        limited.export(List.of(span(A, 3, 0, Attributes.empty())));
        assertEquals(4, target.getFinishedSpanItems().size());
    }

    @Test
    void acceptsOnlyConfiguredModelIdentifiers() {
        var explicit = new AiOnlyExporter(target, 0, 0, System::nanoTime, Set.of("published-alias"));
        explicit.export(List.of(span(A, 1, 0, Attributes.builder().put(OP, "chat")
                .put("gen_ai.request.model", "published-alias").put("gen_ai.response.model", PRIVATE).build())));
        var data = target.getFinishedSpanItems().get(0);
        assertEquals("published-alias", data.getAttributes().get(stringKey("gen_ai.request.model")));
        assertNull(data.getAttributes().get(stringKey("gen_ai.response.model")));
    }

    @Test
    void rejectsInvalidParentCacheConfiguration() {
        assertThrows(IllegalArgumentException.class, () -> new AiOnlyExporter(target, -1, 10, () -> 1, Set.of()));
        assertThrows(IllegalArgumentException.class, () -> new AiOnlyExporter(target, 0, -1, () -> 1, Set.of()));
        assertThrows(IllegalArgumentException.class, () -> new AiOnlyExporter(target, 1, 0, () -> 1, Set.of()));
    }

    @Test
    void neverMatchesRemoteOrForeignParentsEvenWhenANameCollides() {
        var tracked = new AiOnlyExporter(target, 8, 100, () -> 0, Set.of());
        var chat = Attributes.of(stringKey(OP), "chat");
        var localId = context(A, 1);
        var remote = SpanContext.createFromRemoteParent(localId.getTraceId(), localId.getSpanId(),
                localId.getTraceFlags(), localId.getTraceState());
        tracked.export(List.of(span(context(A, 2), remote, chat, true),
                span(context(A, 3), context(B, 5), chat, true), span(A, 1, 0, Attributes.empty())));
        tracked.export(List.of(span(A, 1, 0, Attributes.empty()), span(B, 5, 0, Attributes.empty())));
        var sent = target.getFinishedSpanItems();
        assertEquals(2, sent.size());
        var sentRemote = sent.get(0).getParentSpanContext();
        assertTrue(sentRemote.isRemote());
        assertEquals(remote.getSpanId(), sentRemote.getSpanId());
        assertTrue(sentRemote.getTraceState().isEmpty());
        assertFalse(sent.get(1).getParentSpanContext().isValid());
    }

    @Test
    void laterSiblingsDoNotExtendTheEarliestDeadline() {
        var time = new AtomicLong();
        var limited = new AiOnlyExporter(target, 8, 10, time::get, Set.of());
        var chat = Attributes.of(stringKey(OP), "chat");
        limited.export(List.of(span(A, 2, 1, chat)));
        time.set(9);
        limited.export(List.of(span(A, 3, 1, chat)));
        time.set(10);
        limited.export(List.of(span(A, 1, 0, Attributes.empty())));
        assertEquals(2, target.getFinishedSpanItems().size());
    }

    @Test
    void protectsExistingMatchWhenNewParentIsQueuedAtCapacity() {
        var limited = new AiOnlyExporter(target, 1, 10, () -> 1, Set.of());
        var chat = Attributes.of(stringKey(OP), "chat");
        limited.export(List.of(span(A, 2, 1, chat)));
        limited.export(List.of(span(B, 2, 1, chat), span(A, 1, 0, Attributes.empty())));
        limited.export(List.of(span(B, 1, 0, Attributes.empty())));
        assertEquals(List.of(A, B, A, B), target.getFinishedSpanItems().stream().map(SpanData::getTraceId).toList());
    }

    @Test
    void concurrentBatchesForDifferentTracesDoNotShareParents() throws Exception {
        var tracked = new AiOnlyExporter(target, 96, 60, () -> 1, Set.of());
        var threads = Executors.newFixedThreadPool(8);
        try {
            var futures = IntStream.rangeClosed(1, 48).mapToObj(i -> threads.submit(() -> {
                String trace = "%032x".formatted(i);
                var chat = span(trace, 2, 1, Attributes.of(stringKey(OP), "chat"));
                assertTrue(tracked.export(List.of(chat)).isSuccess());
                assertTrue(tracked.export(List.of(span(trace, 3, 0, Attributes.empty()),
                        span(trace, 1, 0, Attributes.empty()))).isSuccess());
            })).toList();
            for (Future<?> future : futures) future.get(10, TimeUnit.SECONDS);
        } finally {
            threads.shutdownNow();
        }
        var seen = new HashSet<String>();
        for (var item : target.getFinishedSpanItems()) {
            assertTrue(seen.add(item.getTraceId() + item.getSpanId()));
            assertTrue(item.getSpanId().endsWith("1") || item.getSpanId().endsWith("2"));
        }
        assertEquals(96, seen.size());
    }

    @Test
    void noAliasesAreImplicitAndConfiguredSetIsACopy() {
        var aliases = new HashSet<String>();
        var restricted = new AiOnlyExporter(target, 0, 0, () -> 1, aliases);
        aliases.add("gpt-4o-mini");
        restricted.export(List.of(span(A, 2, 1, Attributes.builder().put(OP, "chat")
                .put("gen_ai.request.model", "gpt-4o-mini").put("gen_ai.response.model", PRIVATE).build())));
        assertEquals(Attributes.builder().put(OP, "chat").put(TYPE, "generation").build(),
                target.getFinishedSpanItems().get(0).getAttributes());
    }

    @Test
    void cyclicLinksAndDuplicatesAreBoundedAndUnsampledSpansAreDropped() {
        var chat = Attributes.of(stringKey(OP), "chat");
        var child = span(A, 1, 2, chat);
        var unsampled = SpanContext.create(A, "0000000000000003", TraceFlags.getDefault(), TraceState.getDefault());
        exporter.export(List.of(child, child, span(A, 2, 1, Attributes.empty()),
                span(unsampled, context(A, 2), chat, true),
                span(context(A, 4), SpanContext.getInvalid(), chat, false),
                span(SpanContext.getInvalid(), SpanContext.getInvalid(), chat, true)));
        assertEquals(2, target.getFinishedSpanItems().size());
        assertTrue(exporter.shutdown().isSuccess());
        assertTrue(exporter.shutdown().isSuccess());
        assertFalse(exporter.export(List.of()).isSuccess());
    }

    @Test
    void typedCoreObservationsKeepNoFreeTextOrUnrecognizedType() {
        var types = List.of("generation", "tool", "retriever", "embedding", "guardrail", "agent", "chain", "evaluator");
        var input = IntStream.range(0, types.size()).mapToObj(i ->
                span(A, i + 1, 0, Attributes.of(stringKey(TYPE), types.get(i)))).toList();
        exporter.export(input);
        exporter.export(List.of(span(A, 50, 0, Attributes.of(stringKey(TYPE), PRIVATE)),
                span(A, 51, 0, Attributes.of(stringKey(OP), PRIVATE))));
        var copies = target.getFinishedSpanItems();
        assertEquals(types, copies.stream().map(s -> s.getAttributes().get(stringKey(TYPE))).toList());
        assertFalse(copies.toString().contains(PRIVATE));
    }

    @Test
    void mapsNativeOperationsWithoutUsingUserControlledSpanNames() {
        var operations = List.of("invoke_agent", "embeddings", "retrieval", "framework", "generate_content");
        exporter.export(IntStream.range(0, operations.size()).mapToObj(i -> span(A, i + 1, 0,
                Attributes.of(stringKey(OP), operations.get(i)))).toList());
        var sent = target.getFinishedSpanItems();
        assertEquals(List.of("agent", "embedding", "retriever", "span", "generation"), sent.stream()
                .map(s -> s.getAttributes().get(stringKey(TYPE))).toList());
        assertFalse(sent.toString().contains(PRIVATE));
    }

    private static SpanData span(String trace, int id, int parent, Attributes attributes) {
        return span(context(trace, id), context(trace, parent), attributes, true);
    }

    private static SpanData span(SpanContext context, SpanContext parent, Attributes attributes, boolean ended) {
        var raw = Attributes.of(stringKey("private"), PRIVATE);
        return TestSpanData.builder().setSpanContext(context)
                .setParentSpanContext(parent).setName(PRIVATE)
                .setKind(SpanKind.INTERNAL).setHasEnded(ended)
                .setStartEpochNanos(1123).setEndEpochNanos(1987)
                .setAttributes(attributes).setTotalAttributeCount(attributes.size())
                .setEvents(List.of(EventData.create(1356, PRIVATE, raw))).setTotalRecordedEvents(1)
                .setLinks(List.of(LinkData.create(context(B, 43), raw))).setTotalRecordedLinks(1)
                .setResource(Resource.create(raw)).setInstrumentationScopeInfo(InstrumentationScopeInfo.create(PRIVATE))
                .setStatus(StatusData.create(StatusCode.ERROR, PRIVATE)).build();
    }

    private static SpanContext context(String trace, int id) {
        if (id == 0) return SpanContext.getInvalid();
        return SpanContext.create(trace, "%016x".formatted(id), TraceFlags.getSampled(),
                TraceState.builder().put("vendor", PRIVATE).build());
    }
}
