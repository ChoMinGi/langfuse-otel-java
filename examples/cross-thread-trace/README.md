# Keep a parent trace across threads

Start a parent observation on the main thread, hand its context to a
single-thread executor, and start the child there with `.parent(...)`. The
child stays in the parent's trace even though it runs on another thread.

This example needs **no Langfuse project, no model API key, and no local
library build**. It uses **langfuse-otel-core 0.2.3 from Maven Central** and
sends spans to a small in-memory exporter so the parent link can be checked
locally. The strings are fixed; there is no model call.

```text
cross-thread-parent-success   CHAIN   (main thread)
└── cross-thread-child-success  TOOL  (executor thread)

cross-thread-parent-failed    CHAIN   (main thread)
└── cross-thread-child-failed   TOOL  (executor thread, ERROR)
```

## Run it

You need a JDK **11 or newer**, Git, and internet access to Maven Central.
From the repository root:

```bash
./mvnw -B -ntp -f examples/cross-thread-trace/pom.xml compile exec:java
```

On Windows PowerShell:

```powershell
.\mvnw.cmd -B -ntp -f examples/cross-thread-trace/pom.xml compile exec:java
```

Expected output (IDs differ every run):

```text
success: trace=<id> parent=<span-id> child=<span-id> child.parent=<span-id>
failed: trace=<id> parent=<span-id> child=<span-id> child.parent=<span-id> status=ERROR
Verified parent trace across threads (success + failure).
```

What to look for: in each line, `child.parent` equals `parent`, and both
spans share the same `trace`. The program checks this itself and exits
non-zero if the link is wrong. The failed run also checks that both spans
end with `ERROR` status.

Run the same check as a test:

```bash
./mvnw -B -ntp -f examples/cross-thread-trace/pom.xml verify
```

## How the hand-off works

[CrossThreadTrace.java](src/main/java/com/example/CrossThreadTrace.java) is
the whole example. The parts that matter:

- Capture `parent.context()` — a `Context`, not a `Scope` — and pass it into
  the executor task. A scope belongs to the thread that opened it; a context
  can be handed to another thread.
- Inside the worker, start the child with `.parent(parentContext)` and open
  its scope there with `makeCurrent()`. The scope is opened and closed on
  the worker thread only.
- Wait for the child (`Future.get`) before closing the parent, so the child
  finishes first. Each observation ends once: `close()` on success,
  `fail(...)` on failure.
- Shut the executor down in a `finally`, so it stops even when the task
  fails. The example waits for termination and fails loudly if it does not
  stop.

The failed run mirrors the success run: the worker catches the failure,
calls `child.fail(failure)`, and rethrows; the main thread unwraps the
`ExecutionException` and calls `parent.fail(cause)`.

## Use it in your application

- Replace the fixed strings and the in-memory exporter with your real work
  and exporter. If your application already owns OpenTelemetry, keep using
  `LangfuseOtel.externalBuilder(sdk)`; otherwise `LangfuseOtel.builder()`
  owns the SDK, as in the [first-trace example](../first-trace/).
- Keep one `LangfuseOtel` instance for the application's lifetime, and keep
  the executor yours: propagation into application-owned executors is the
  application's job, which is exactly the hand-off shown here.
- Input/output are recorded with the library's default content policy
  (metadata-only). Choose a capture policy before recording real input or
  output; the first-trace example shows `ContentCapturePolicy.captureAll()`
  for fixed demo strings.
- For async completion, cancellation, and errors beyond a plain `Future`,
  see the [observation guide](../../docs/OBSERVATION-API.md).

## Troubleshooting

| Symptom | Next check |
| --- | --- |
| Java/compilation error | `java -version` and `./mvnw -version` must select JDK 11+. |
| Dependency resolution failed | Check network/proxy access to Maven Central. Retry with `-U` if a failed download was cached. |
| `Missing span` or a parent-link error | The child was probably started without `.parent(parentContext)`, or the parent closed before the child finished. |
| The program hangs | The executor was not shut down. Keep `shutdown()` in a `finally` and wait for termination. |
