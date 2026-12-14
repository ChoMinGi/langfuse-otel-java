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
observation. Unsafe identifiers or ambiguous tool matches are omitted rather
than guessed.

A correlated tool span records `gen_ai.tool.call.id` and an eligible tool name
as metadata. Generation spans may record compact IDs for tool calls emitted by
the model and for tool results supplied back to it. These IDs are not tool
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

## Boundaries

This recipe does not correct cumulative token reporting in the default
internally orchestrated Spring AI loop. It does not guarantee the synchronous
topology for SSE or provide automatic framework worker propagation, automatic
parallel execution, TTFT, retry aggregation, or new Spring AI 2.x / Boot 4
compatibility. Treat supported matrices and Langfuse read-back as separate
verification claims, not consequences of this architecture.
