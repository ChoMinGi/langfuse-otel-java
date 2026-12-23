package io.github.chomingi.langfuse.otel;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.AttributesBuilder;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.Set;

/** Internal fail-safe exception event recorder shared by manual and automatic instrumentation. */
final class ExceptionRecorder {

    private static final String EXCEPTION_EVENT_NAME = "exception";
    private static final AttributeKey<String> EXCEPTION_TYPE = AttributeKey.stringKey("exception.type");
    private static final AttributeKey<String> EXCEPTION_MESSAGE = AttributeKey.stringKey("exception.message");
    private static final AttributeKey<String> EXCEPTION_STACKTRACE = AttributeKey.stringKey("exception.stacktrace");
    private static final ExceptionCapturePolicy TYPE_ONLY = ExceptionCapturePolicy.typeOnly();
    // Limit the complete stack passed to custom redactors.
    private static final int MAX_STACK_REDACTION_INPUT = 1_048_576;

    private ExceptionRecorder() {}

    static void recordTypeOnly(Span span, Throwable throwable) {
        record(span, throwable, TYPE_ONLY);
    }

    static void record(Span span, Throwable throwable, ExceptionCapturePolicy policy) {
        if (span == null || throwable == null || policy == null) {
            return;
        }

        try {
            if (!span.isRecording()) return;
            prepare(throwable, policy, false).applyTo(span);
        } catch (Throwable ignored) {
            // Preserve the legacy fail-safe contract, including its treatment of fatal errors.
        }
    }

    // Runs user code before the observation acquires its mutation lock.
    static ExceptionDetails prepare(Throwable throwable, ExceptionCapturePolicy policy, boolean propagateFatal) {
        String type = throwable.getClass().getName();
        String message = policy.isMessageCaptureEnabled()
                ? policy.capture(ExceptionCaptureType.MESSAGE, safeMessage(throwable, propagateFatal), propagateFatal)
                : null;
        String stackTrace = policy.isStackTraceCaptureEnabled()
                ? policy.capture(ExceptionCaptureType.STACK_TRACE,
                        renderStackTrace(throwable, policy, propagateFatal), propagateFatal)
                : null;
        AttributesBuilder attributes = Attributes.builder().put(EXCEPTION_TYPE, type);
        if (message != null) attributes.put(EXCEPTION_MESSAGE, message);
        if (stackTrace != null) attributes.put(EXCEPTION_STACKTRACE, stackTrace);
        return new ExceptionDetails(type, message, attributes.build());
    }

    static final class ExceptionDetails {
        private final String type;
        private final String message;
        private final Attributes attributes;

        private ExceptionDetails(String type, String message, Attributes attributes) {
            this.type = type;
            this.message = message;
            this.attributes = attributes;
        }

        void applyTo(Span span) {
            span.addEvent(EXCEPTION_EVENT_NAME, attributes);
            if (message != null) span.setStatus(StatusCode.ERROR, message);
            else span.setStatus(StatusCode.ERROR);
            span.setAttribute(LangfuseAttributes.OBSERVATION_STATUS_MESSAGE, message != null ? message : type);
            span.setAttribute(LangfuseAttributes.OBSERVATION_LEVEL, "ERROR");
        }
    }

    private static String safeMessage(Throwable throwable, boolean propagateFatal) {
        try {
            return throwable.getMessage();
        } catch (Throwable failure) {
            if (propagateFatal) ObservationFailureSupport.rethrowIfFatal(failure);
            return null;
        }
    }

    /** Walk the graph in JDK display order without recursing or rendering throwable messages. */
    private static String renderStackTrace(Throwable throwable, ExceptionCapturePolicy policy, boolean propagateFatal) {
        try {
            StringBuilder rendered = new StringBuilder(512);
            Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
            Deque<PendingThrowable> pending = new ArrayDeque<>();
            pending.push(new PendingThrowable(throwable, "", 0));
            int limit = policy.hasCustomRedactor()
                    ? Math.max(MAX_STACK_REDACTION_INPUT, policy.getMaxLength()) : policy.getMaxLength();
            // Include the first line that crosses the limit so the policy can handle surrogate pairs.
            while (!pending.isEmpty() && rendered.length() <= limit) {
                PendingThrowable next = pending.peek();
                if (next.suppressed == null) {
                    if (!visited.add(next.throwable)) {
                        rendered.append("\t".repeat(next.indent)).append(next.caption)
                                .append("[CIRCULAR REFERENCE: ").append(next.throwable.getClass().getName()).append("]\n");
                        pending.pop();
                        continue;
                    }
                    next.appendFrames(rendered, limit, propagateFatal);
                    if (rendered.length() > limit) break;
                    next.suppressed = safeSuppressed(next.throwable, propagateFatal);
                }

                // Resume this node after each suppressed subtree, then follow its cause.
                if (next.index < next.suppressed.length) {
                    pending.push(new PendingThrowable(next.suppressed[next.index++], "Suppressed: ", next.indent + 1));
                } else {
                    pending.pop();
                    Throwable cause = safeCause(next.throwable, propagateFatal);
                    if (cause != null) pending.push(new PendingThrowable(cause, "Caused by: ", next.indent));
                }
            }
            // Never give a custom redactor a partial stack.
            if (policy.hasCustomRedactor() && rendered.length() > limit) return null;
            return rendered.toString();
        } catch (Throwable failure) {
            if (propagateFatal) ObservationFailureSupport.rethrowIfFatal(failure);
            return null;
        }
    }

    private static final class PendingThrowable {
        private final Throwable throwable;
        private final String caption;
        private final int indent;
        private Throwable[] suppressed;
        private int index;

        private PendingThrowable(Throwable throwable, String caption, int indent) {
            this.throwable = throwable;
            this.caption = caption;
            this.indent = indent;
        }

        private void appendFrames(StringBuilder rendered, int limit, boolean propagateFatal) {
            String prefix = "\t".repeat(indent);
            rendered.append(prefix).append(caption).append(throwable.getClass().getName()).append('\n');
            if (rendered.length() > limit) return;
            for (StackTraceElement frame : safeStackTrace(throwable, propagateFatal)) {
                rendered.append(prefix).append("\tat ").append(frame).append('\n');
                if (rendered.length() > limit) return;
            }
        }
    }

    private static StackTraceElement[] safeStackTrace(Throwable throwable, boolean propagateFatal) {
        try {
            StackTraceElement[] stackTrace = throwable.getStackTrace();
            return stackTrace != null ? stackTrace : new StackTraceElement[0];
        } catch (Throwable failure) {
            if (propagateFatal) ObservationFailureSupport.rethrowIfFatal(failure);
            return new StackTraceElement[0];
        }
    }

    private static Throwable[] safeSuppressed(Throwable throwable, boolean propagateFatal) {
        try {
            Throwable[] suppressed = throwable.getSuppressed();
            return suppressed != null ? suppressed : new Throwable[0];
        } catch (Throwable failure) {
            if (propagateFatal) ObservationFailureSupport.rethrowIfFatal(failure);
            return new Throwable[0];
        }
    }

    private static Throwable safeCause(Throwable throwable, boolean propagateFatal) {
        try {
            return throwable.getCause();
        } catch (Throwable failure) {
            if (propagateFatal) ObservationFailureSupport.rethrowIfFatal(failure);
            return null;
        }
    }
}
