# Native Spring AI tool observability (P1-1)

This is an opt-in recipe for applications that own the tool loop. It uses Spring AI
observations and the application's OpenTelemetry SDK; the starter adds attributes to
those spans rather than creating a second model or tool span. It does not change the
default decorator or take over framework orchestration.

For the model-managed OpenAI loop, the starter also offers
[opt-in per-call usage validation](spring-boot.md#per-call-openai-usage).
That option preserves the existing loop. The baseline and application-managed
recipe below describe behavior with this option disabled.

## What the baseline shows

A synthetic HTTP provider accepted two actual OpenAI chat-completion requests: the
first selected a coupon-policy tool, and the second consumed its result and returned
the final answer. The tools and responses contained no customer data.

| Measurement | First round | Second round | Workflow sum |
| --- | ---: | ---: | ---: |
| Provider input / output tokens | 5 / 3 | 11 / 7 | 16 / 10 (26 total) |
| Official Spring AI internal loop (standard OTel usage attributes) | 5 / 3 | 16 / 10 | 21 / 13 (34 total) |
| P0 native adapter with internal loop (Langfuse usage details) | 5 / 3 | 16 / 10 | 21 / 13 (34 total) |
| P1 opt-in external loop (Langfuse usage details) | 5 / 3 | 11 / 7 | 16 / 10 (26 total) |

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
correlation while the default manager executes only when its selected generation
has exactly one provider call with a valid, unique ID and the callback is
explicitly supplied in the prompt options. The per-execution callback records
the ID only when actually invoked in the active native tool observation with
the same workflow parent and original ToolDefinition instance. The definition,
metadata, result and exception policy are unchanged. A reentrant observation
under the same parent cannot consume a pending ID. The helper
does not infer IDs by name, arguments, or order and keeps no shared ThreadLocal.
Calls resolved by a resolver without that marker and unsplit duplicate/multi-call
batches still execute through Spring AI with the original history, without
per-tool IDs. The model spans still carry the provider's emitted and
returned ID lists. An application already splitting work across its own workers
must validate that provider IDs are unique before splitting, and give each worker
the exact call it selected. The helper does not split a batch, rewrite messages
or add retries on its own.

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
application-managed concurrent workers with identical tool arguments, a native
unsplit multi-call batch, Return Direct without a second model call, blank
arguments, a later provider choice containing the tool call, and a recovered
tool failure. The test receiver decodes every OTLP batch to check that the raw
synthetic arguments, result, definition description and schema, and exception
do not escape in attributes or events. Default/opt-in capture and redactor
failure are tested separately. Dedicated boundary tests cover a resolver starting
the same named tool with the same arguments under the same parent, duplicate
or invalid provider IDs, nested explicit calls, and same-thread reuse after
callback and resolver exceptions.

The [sanitized 4.97.0 read-back](evidence/native-tool-workflow-langfuse-4.97.0.jsonl)
contains the native workflow ID, parent edges, two `GENERATION` observations
(5/3 and 11/7 tokens) and one `TOOL` with the provider ID and masked content.
The read-back now checks the exact value at the flat JSON key
`metadata["attributes.gen_ai.tool.call.id"]`.
The explicit workflow root is a `SPAN`. The original provider usage is preserved
without inventing provider data; this does not test a monetary price or bill.
The same Docker check runs in CI and retains its own evidence artifact.
Because this PR targets the unmerged P0 branch, a push to the exact stacked
P1 branch runs the existing CI jobs; the main trigger and release gates are unchanged. The
first recorded run preceded the stricter exact-ID rule and is retained with
its original source commit. Later runs retained their exact source commits; the review run also checks
the flat metadata key against the provider's actual ID.

The [red/green review evidence](evidence/native-tool-correlation-review.jsonl)
records the same-name/same-arguments resolver reentry and repeated provider ID
on both Spring AI versions before and after the fix. The current tests also
use one callback simultaneously under two roots and compare original
definition/metadata identity, ToolContext contents, execution counts, Return
Direct, and results. No ID is carried in the callback instance supplied by
the application, and a subsequent unwrapped invocation does not inherit an ID.

## Upstream extension points

The [1.1.8 ToolCallAdvisor](https://github.com/spring-projects/spring-ai/blob/v1.1.8/spring-ai-client-chat/src/main/java/org/springframework/ai/chat/client/advisor/ToolCallAdvisor.java)
is a supported way for an application to choose external orchestration. It
disables the model's internal execution for its requests, sends each fresh
round through the downstream advisor chain, and accepts a ToolCallingManager.
An application can wrap its native manager at that seam and call the helper,
but this library does not register or replace the advisor, and the advisor
integration itself was source-reviewed, not run in this test matrix. This is
not a hook into the default model-managed loop.

The public OpenAiApi client methods can expose the typed per-request response
or SSE chunks before aggregation; a custom client would be OpenAI-specific,
would need separate retry/stream attribution, and can receive no usage from
the provider. Neither version exposes exact per-round usage through the
native ChatModelObservationContext for the internal loop. The opt-in typed client wrapper now reads the response before aggregation.
It does not install a transport interceptor or subtract prior usage. See the
[standalone upstream reproduction](native-tool-usage-upstream-repro.md).

The [Spring AI 2.x migration notes](https://docs.spring.io/spring-ai/reference/2.0/upgrade-notes.html)
describe moving model-internal execution to ToolCallingAdvisor or application
execution. That is a possible future integration seam, not a Spring AI 2.x
compatibility claim.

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
