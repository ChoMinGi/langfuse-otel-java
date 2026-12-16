package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.trace.data.SpanData;
import org.junit.jupiter.api.Test;

class CrossThreadTraceTest {

    @Test
    void childKeepsParentTraceAcrossThreadsForSuccessAndFailure() throws Exception {
        CrossThreadTrace.Result result = CrossThreadTrace.run();

        assertTrue(result.executorTerminated);
        assertEquals(4, result.spans.size());
        assertScenario(result, "success", false);
        assertScenario(result, "failed", true);
    }

    private static void assertScenario(CrossThreadTrace.Result result, String suffix, boolean failed) {
        SpanData parent = CrossThreadTrace.spanNamed(result.spans, "cross-thread-parent-" + suffix);
        SpanData child = CrossThreadTrace.spanNamed(result.spans, "cross-thread-child-" + suffix);

        assertEquals(parent.getTraceId(), child.getTraceId());
        assertEquals(parent.getSpanId(), child.getParentSpanId());
        if (failed) {
            assertEquals(StatusCode.ERROR, child.getStatus().getStatusCode());
            assertEquals(StatusCode.ERROR, parent.getStatus().getStatusCode());
        } else {
            assertNotEquals(StatusCode.ERROR, child.getStatus().getStatusCode());
            assertNotEquals(StatusCode.ERROR, parent.getStatus().getStatusCode());
        }
    }
}
