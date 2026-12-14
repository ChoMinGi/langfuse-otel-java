# Native Spring AI tool observability (P1-1)

This is an opt-in recipe for applications that own the tool loop. It uses Spring AI
observations and the application's OpenTelemetry SDK; the starter adds attributes to
those spans rather than creating a second model or tool span. It does not change the
default decorator or take over framework orchestration.

## What the baseline shows

A synthetic HTTP provider accepted two actual OpenAI chat-completion requests: the
first selected a coupon-policy tool, and the second consumed its result and returned
the final answer. The tools and responses contained no customer data.

| Measurement | First round | Second round | Workflow sum |
| --- | ---: | ---: | ---: |
| Provider input / output tokens | 5 / 3 | 11 / 7 | 16 / 10 (26 total) |
| P0 native spans' input / output tokens | 5 / 3 | 16 / 10 | 21 / 13 (34 total) |

With an application-owned workflow observation, the synchronous native topology
was a root with three siblings: first model round, one tool execution, second model
round. The final answer was the second model response, not a separate generation.
Spring AI closes each synchronous chat observation before executing tools and
recursively calling the model. However, it puts cumulative usage on the recursive
round's response. Summing those native values therefore counts the first round
twice. This behavior is visible in the
[Spring AI 1.0.9 model](https://github.com/spring-projects/spring-ai/blob/v1.0.9/models/spring-ai-openai/src/main/java/org/springframework/ai/openai/OpenAiChatModel.java#L184-L260)
and the [1.1.8 model](https://github.com/spring-projects/spring-ai/blob/v1.1.8/models/spring-ai-openai/src/main/java/org/springframework/ai/openai/OpenAiChatModel.java#L184-L260).

## Use an application-owned loop

1. Enable the starter's native mode (`langfuse.spring-ai.instrumentation=native`).
   Use one application-owned `ObservationRegistry` for the workflow, model and
   native tool manager, and keep the application-owned OTel exporter.
2. Open an explicit workflow observation around the execution. For
   `OpenAiChatModel`, set `OpenAiChatOptions.builder().internalToolExecutionEnabled(false)`
   and provide the application callbacks or resolver. Preserve those options in the
   original `Prompt` and on subsequent rounds.
3. Call the model. If it returns tool calls, execute
   `SpringAiToolObservability.executeToolCalls(registry, toolManager, prompt, response)`.
   Use the original prompt and exact response for that round. Honor
   `ToolExecutionResult.returnDirect()` and preserve the application's loop limit,
   error policy and cancellation behavior.
4. For a follow-up model round, build a new `Prompt` with the tool manager's
   `conversationHistory()` and the original options. Use a fresh public model
   call rather than passing the previous response as cumulative state. Each
   round can now report its own observed usage.
5. Optional: if your tool exception processor turns a tool exception into a result,
   wrap that existing processor when configuring the native manager:
   `SpringAiToolObservability.observeHandledErrors(registry, existingProcessor)`.
   This marks the tool observation as errored without changing the returned
   tool result or the processor's exception behavior. A recovered result remains
   available to the application; the errored tool span does not capture it as output.

The default Spring AI manager executes multiple tool calls sequentially. For
explicit application-managed concurrency, give each worker its own assigned
response, propagate the workflow observation with the application's context
mechanism, and invoke the helper on the worker that executes the native manager.
The helper does not start tasks, schedule tool calls, or propagate thread-local
state to workers created inside a custom manager. Multiple tool calls returned
by a model do not by themselves imply parallel execution.

## Correlation and capture

Spring AI's native tool context exposes the definition, arguments and result, but
does not carry the provider Tool Call ID. The native manager copies that ID into
the tool response after the tool observation has stopped. The helper provides
correlation while the manager executes; it does not alter the input or returned
messages. Correlation is scoped to the executing thread and matching parent
observation. Unsafe identifiers or ambiguous tool matches within a response are omitted rather
than guessed. An application that splits a response across workers must reject duplicate
IDs before splitting: each worker can only validate the subset it receives.

A correlated tool span records `gen_ai.tool.call.id` and an eligible tool name
as metadata. Generation spans may record compact IDs for tool calls emitted by
the model (`spring_ai.langfuse.tool.request.ids`) and for tool results supplied
back to it (`spring_ai.langfuse.tool.response.ids`). These are adapter-specific
generation metadata keys, not additional OpenTelemetry GenAI standard attributes. These IDs are not tool
arguments or results. Prefer opaque identifiers; do not encode sensitive data
in tool names or IDs.

Existing capture settings remain opt-in and apply the existing redactor to tool
arguments, results and exception content. Keep native framework content logging
disabled as directed in the
[P0 native observation notes](native-observation-p0-verification.md). These
protections do not sanitize application or provider logs or unrelated export
pipelines. A configuration that recovers by returning a tool result can hide
the throwable from ordinary native callbacks; use the explicit processor adapter
if that distinction matters. Missing callbacks are rejected upstream before a
tool execution observation exists.

## Reproduce and verify

```bash
for spring_ai in 1.0.9 1.1.8; do
  ./mvnw -B -ntp -pl langfuse-otel-spring-boot-starter -am \
    -Dspring-ai.version="$spring_ai" -Dtest=SpringAiNativeToolWorkflowTest \
    -Dsurefire.failIfNoSpecifiedTests=false clean test
done
LANGFUSE_E2E_VERSION=4.97.0 ./e2e/langfuse-docker/run.sh
```

The tests use a real `OpenAiChatModel` connected to a loopback HTTP/SSE provider
and a deterministic coupon callback. They compare native Spring AI without the
starter and the P0 internal loop against the explicit application loop. On both
Spring AI versions they cover a single tool turn, a second tool round, SSE,
application-managed concurrent workers with identical tool arguments, blank
arguments, a later provider choice containing the tool call, and a recovered
tool failure. The test receiver decodes every OTLP batch to check that the raw
synthetic arguments, result, and exception do not escape in attributes or events;
default/opt-in capture and redactor failure are tested separately.

The [sanitized 4.97.0 read-back](evidence/native-tool-workflow-langfuse-4.97.0.jsonl)
contains the native workflow ID, parent edges, two `GENERATION` observations
(5/3 and 11/7 tokens) and one `TOOL` with the provider ID and masked content.
The explicit workflow root is a `SPAN`. The original provider usage is preserved
without inventing provider data; this does not test a monetary price or bill.
The same Docker check runs in CI and retains its own evidence artifact. The
first recorded run used the implementation before the follow-up blank-argument
and multi-choice fixes; CI runs the checks on the final branch.

## Boundaries

This recipe does not correct cumulative token reporting in the default
internally orchestrated Spring AI loop. It does not guarantee the same
topology for internally orchestrated SSE or provide automatic framework worker propagation, automatic
parallel execution, TTFT, retry aggregation, or new Spring AI 2.x / Boot 4
compatibility. Treat supported matrices and Langfuse read-back as separate
verification claims, not consequences of this architecture.

For P1-2, first reproduce the native Advisor/VectorStore boundaries with the
coupon policy fixture. Confirm parent edges and callback cardinality before
handling retrieval metadata. In particular, check that native document or query
attributes cannot bypass capture policy; do not create duplicate retriever spans
to compensate for missing metadata.
