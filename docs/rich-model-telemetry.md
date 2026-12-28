# Rich model telemetry validation

Baseline: P1-2 at `2d14f0ee2880910bffde6ac4357b6cf98a6606e4` on the PR #57 branch.

## Conversation metadata

`SpringAiNativeModelTelemetryTest` drives two turns through the real Spring AI OpenAI chat model and a local synthetic HTTP endpoint. It supplies a reserved-domain email as the conversation key and asserts that ChatMemory still uses that exact key and the second provider request includes the first turn. The full protobuf-decoded OTLP payload is inspected and matched to the finished span IDs.

On Java 17 with Spring AI 1.0.9 and 1.1.8, the official convention exported the key as `spring.ai.chat.client.conversation.id`. The P1-2 native baseline reproduced the same exposure; after protection, the local OTLP regression passed on both versions. Default native mode removes this framework attribute from both observation key lists, does not rename it to a Langfuse session, and does not change ChatMemory or application configuration. Explicit application-owned session and user IDs are distinct APIs. Do not pass PII into those identifiers. Custom conventions that add the same value under other keys, independent exporters or handlers, and application/provider logs are outside this proof.

The 4.97.0 acceptance test also reads the exact expanded metadata key, not just `sessionId`, and verifies every exported span ID and parent link. It checks the effective request alias against the synthetic HTTP request, the response version in native OTLP, and the model selected by Langfuse. Credentials and markers are synthetic; evidence should contain trace IDs and boolean outcomes, not contents.

## Receiver contracts to verify

- In 4.97.0 explicit `langfuse.observation.model.name` wins, followed by `litellm.provider.model`, `gen_ai.response.model`, `ai.model.id`, then `gen_ai.request.model`. Request alias and response version must remain distinct. Use a reported response model for receiver attribution; do not pretend the response was present if it was absent.
- Capture policy applies to automatic model content. The public legacy fluent `input(Object)` / `output(Object)` path uses `String.valueOf` and is not an automatic structured-content or redaction path. Existing framework decorators vary in whether they pre-encode message arrays. A v2 read-back of structured messages must parse once to an actual JSON value.
- Only add rich usage when a known provider field is available and its inclusion in the enclosing totals is verified. Use disjoint Langfuse buckets; do not estimate unknown values or subtract prior Span usage. For the internal Spring AI 1.x OpenAI tool loop, [opt-in usage validation](spring-boot.md#per-call-openai-usage) can now source per-call counts before aggregation. The baseline without validation still receives cumulative usage.

### Captured first read-back

On 2026-12-15, the full 4.97.0 Docker script passed in the default framework version (Spring AI 1.0.9). The official pipeline stored the exact raw metadata key on two traces; the native pipeline did not store it on either trace. Four existing observations per turn, one chat generation, parent IDs, response model and 8 tokens per request matched. See [sanitized read-back rows](evidence/native-model-conversation-langfuse-4.97.0.jsonl). Spring AI 1.1.8 has the matching local OTLP proof; its Docker read-back is not represented by these rows.

## Request and response model

Synthetic decorator fixtures reproduced an overwritten request alias in five paths: Spring AI synchronous chat, streaming chat and embedding, and LangChain4j synchronous and streaming chat. Now the decorator keeps the requested model attribute unchanged. A nonblank response model populates both the standard response attribute and the explicit Langfuse model attribute. If it is missing, no response identity is fabricated and the receiver can fall back to the request model. Native Spring AI already emits the separate attributes in the tested workflow. No public Core API or framework invocation changed.

## OpenAI usage details

The typed Spring AI OpenAI bridge is used only when internal Tool execution is explicitly disabled and the native response counts match the framework counts where both are supplied. The internal Tool loop can reuse a preceding response's Usage, so equal totals alone are insufficient to prove a current-call breakdown. Other cases keep existing aggregate behavior. The OpenAI module remains non-transitive and is not loaded for unsupported native Usage types.

For the measured response, supplied input 1,000 includes cache reads 400 and supplied output 500 includes reasoning 200. The same observation carries exclusive Langfuse buckets 600 / 400 / 300 / 200, total 1,500. Langfuse 4.97.0 read-back for both Spring AI versions asserted each field, not just total. The enclosing standard OTel counts are not changed for valid supplied values. Malformed details are omitted without subtraction, and known missing counts are not filled with the framework's normalized zero. These initial usage-only rows were collected without a price table. The separately priced two-version read-back below verifies synthetic costs, not provider billing. The initial rows do not cover streaming or the LangChain4j provider breakdown.

See [sanitized two-version read-back](evidence/native-model-usage-langfuse-4.97.0.jsonl).

## Capture and compatibility matrix

`langfuse.spring-ai.structured-content=true` is optional and applies only in native mode. Existing input/output flags remain independent and default off. Without the new setting the old content representation is unchanged. The capture policy's redactor still sees one serialized input or output value after a bounded projection. The library validates the result after redaction and length limiting. If the payload cannot be encoded, is oversized or is no longer valid, it is omitted; raw content is never a fallback. Existing public record methods are unchanged. The new `recordValidatedContent` method gives adapters a post-policy validation gate without a JSON dependency in Core.

| Path | Captured shape | Usage details | Finish reason |
|---|---|---|---|
| Spring AI native 1.0.9 / 1.1.8 | Existing text by default; opt-in ordered roles, text and safe media categories, exact tool ID with arguments/result as strings, per-choice ordinal | Typed OpenAI when isolated from internal Tool execution; base counts otherwise | Existing native attributes, plus the actual framework reason per structured choice |
| Spring AI decorator | Existing role/content input and text output | Existing base counts; no provider breakdown claim | No new automatic field |
| LangChain4j decorator 1.0.0 / 1.18.0 | Existing role/content input shape and text output; explicit known text only, no opaque object conversion | Typed OpenAI when provided; final SSE chunk verified in both versions | Framework enum when reported; failure/cancel are separate |
| Compatibility limits | No binary/Base64, signed URL, file path, arbitrary provider metadata, or reasoning text in structured output. Spring AI media category only (no body or URI). | No estimated Cache Write or Audio tokens; provider-specific support is not implied. | Unknown/missing values are not synthesized. |

Metadata boundary: a framework's custom observation convention, manually set session/user IDs, independent tracers or loggers do not necessarily pass through these controls. The default ChatClient convention's raw key is explicitly removed only in native mode. Provider OpenAI adapter dependencies are provided and optional; they do not install an application provider or alter Tool/Retry execution.

### Boundaries confirmed during review

- Both pinned Spring AI 1.x terminal streaming aggregators rebuild a scalar `DefaultUsage` and a single choice. The native streaming Observation cannot recover provider cache/reasoning details or multiple choices from that aggregate. No per-chunk interception or subtraction was introduced. The separate LangChain4j OpenAI SSE path does expose a typed final Usage chunk.
- Native ChatClient conversation ID, model response ID and raw stop sequences are not forwarded by the managed handlers. The client still sees the original response ID, and the provider request still receives the application's stop sequences. Native finish reasons are restricted to known values (verbatim casing) and structured output retains the actual returned choice position; an unknown value is omitted, not renamed.
- Explicit application context identifiers and custom attributes are application-owned; the telemetry integration does not turn data into anonymous IDs or inspect arbitrary metadata. Frameworks that swap in custom handlers/conventions or exporters must enforce policy on those independent paths.
- The OpenAI Spring provider dependency is present only for its compile-time typed Usage record. Its WebFlux transitive dependency is excluded from that provided path because the starter neither requires nor provides the OpenAI HTTP stack. WebFlux remains a test-scoped dependency for the fixture. Applications own any WebFlux dependency they add directly or receive through their own provider. No license, scanner, coverage, or API criteria were relaxed.

The Spring AI VectorStore convention can still emit configured collection/namespace names as infrastructure metadata. Use opaque deployment names rather than tenant or user identifiers in those fields. This is distinct from query/filter/content protection; no claim is made that arbitrary application-generated identifiers or external exporters are automatically anonymized.

### Final local receiver comparison

In the full Langfuse 4.97.0 Docker regression on December 15, both supported Spring AI versions passed the exact read-back of the original pipeline, the protected native pipeline, the rich usage fixture and opt-in structured content. Each turn still produced four spans and one generation. The test checks exact raw OTLP span IDs and read-back parent IDs, and parses the input and output exactly once to verify the stored structured representation. Response ID/stop markers do not appear in protected traces.

Only the disposable Langfuse project defines synthetic prices. It charges $0.0012 regular input, $0.0004 cached input, $0.0024 regular output and $0.0008 reasoning. For 1,500 supplied tokens the stored total cost is $0.0048, not a cost on 2,100 tokens. This is a receiver calculation check with invented prices, not a provider invoice or a claim about every real price table. See [sanitized final proof](evidence/rich-model-telemetry-langfuse-4.97.0.jsonl).

Java 17 full regressions passed with Spring AI 1.0.9 / LangChain4j 1.0.0 and Spring AI 1.1.8 / LangChain4j 1.18.0. The unchanged quality profile passed API compatibility, SpotBugs and license checks. Trivy 0.72.0 found zero high/critical vulnerabilities in the regenerated release SBOM. The WebFlux used by framework test fixtures is separate from this published graph. Tests did not use commercial APIs, customer data, production Langfuse or Langfuse Cloud.

## Follow-up acceptance review

The two pinned Spring AI versions were checked with two extra HTTP cases. A provider omitted the entire usage object; the adapter suppresses Spring's `EmptyUsage` zero placeholders and the receiver does not store input/output/total counts. Real reported zeros in the typed path remain supplied values. A separate control keeps explicitly set opaque Langfuse session and user IDs unchanged while removing the separate ChatMemory key from telemetry. See [read-back evidence](evidence/p13-final-review-langfuse-4.97.0.jsonl).

In the Spring decorator, a partial prompt options object without a model now retains the model from the delegate's advertised defaults. It is not derived from the response. The direct SSE fixture now fragments tool arguments across provider chunks and verifies one actual tool execution, the exact same Tool Call ID and ordered redacted argument/result in the projected model messages, and 8 + 18 actual tokens at completion. The framework remains responsible for assembling chunks; no new streaming lifecycle behavior was introduced.

The same five decorator paths were also run in an isolated local matrix with the provider response model omitted: Spring AI synchronous chat, streaming chat and embedding, plus LangChain4j synchronous and streaming chat. For both pinned framework pairs on Java 17, the existing request alias was retained, and both the response model and explicit Langfuse model attributes were absent. This is decorator-level evidence, not a claim that a provider always sends the request alias back.

The fragmented SSE scenario is verified at the application/provider and projected-span boundaries. The separate Langfuse 4.97.0 receiver fixtures prove missing Usage, explicitly configured identity preservation, and the four synthetic cost buckets; they do not establish real provider billing.
