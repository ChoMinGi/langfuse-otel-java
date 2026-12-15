# Rich model telemetry validation

Baseline: P1-2 at `2d14f0ee2880910bffde6ac4357b6cf98a6606e4` on the PR #57 branch.

## Conversation metadata

`SpringAiNativeModelTelemetryTest` drives two turns through the real Spring AI OpenAI chat model and a local synthetic HTTP endpoint. It supplies a reserved-domain email as the conversation key and asserts that ChatMemory still uses that exact key and the second provider request includes the first turn. The full protobuf-decoded OTLP payload is inspected and matched to the finished span IDs.

On Java 17 with Spring AI 1.0.9 and 1.1.8, the official convention exported the key as `spring.ai.chat.client.conversation.id`. The P1-2 native baseline reproduced the same exposure; after protection, the local OTLP regression passed on both versions. Default native mode removes this framework attribute from both observation key lists, does not rename it to a Langfuse session, and does not change ChatMemory or application configuration. Explicit application-owned session and user IDs are distinct APIs. Do not pass PII into those identifiers. Custom conventions that add the same value under other keys, independent exporters or handlers, and application/provider logs are outside this proof.

The 4.97.0 acceptance test also reads the exact expanded metadata key, not just `sessionId`, and verifies every exported span ID and parent link. It checks the effective request alias against the synthetic HTTP request, the response version in native OTLP, and the model selected by Langfuse. Credentials and markers are synthetic; evidence should contain trace IDs and boolean outcomes, not contents.

## Receiver contracts to verify

- In 4.97.0 explicit `langfuse.observation.model.name` wins, followed by `litellm.provider.model`, `gen_ai.response.model`, `ai.model.id`, then `gen_ai.request.model`. Request alias and response version must remain distinct. Use a reported response model for receiver attribution; do not pretend the response was present if it was absent.
- Capture policy applies to automatic model content. The public legacy fluent `input(Object)` / `output(Object)` path uses `String.valueOf` and is not an automatic structured-content or redaction path. Existing framework decorators vary in whether they pre-encode message arrays. A v2 read-back of structured messages must parse once to an actual JSON value.
- Only add rich usage when a known provider field is available and its inclusion in the enclosing totals is verified. Use disjoint Langfuse buckets; do not estimate unknown values or subtract prior Span usage. Spring AI 1.x's internal tool-loop accumulation remains an upstream limitation.

### Captured first read-back

On 2026-12-15, the full 4.97.0 Docker script passed in the default framework version (Spring AI 1.0.9). The official pipeline stored the exact raw metadata key on two traces; the native pipeline did not store it on either trace. Four existing observations per turn, one chat generation, parent IDs, response model and 8 tokens per request matched. See [sanitized read-back rows](evidence/native-model-conversation-langfuse-4.97.0.jsonl). Spring AI 1.1.8 has the matching local OTLP proof; its Docker read-back is not represented by these rows.

## Request and response model

Synthetic decorator fixtures reproduced an overwritten request alias in five paths: Spring AI synchronous chat, streaming chat and embedding, and LangChain4j synchronous and streaming chat. Now the decorator keeps the requested model attribute unchanged. A nonblank response model populates both the standard response attribute and the explicit Langfuse model attribute. If it is missing, no response identity is fabricated and the receiver can fall back to the request model. Native Spring AI already emits the separate attributes in the tested workflow. No public Core API or framework invocation changed.

## OpenAI usage details

The typed Spring AI OpenAI bridge is used only when internal Tool execution is explicitly disabled and the native response counts match the framework counts where both are supplied. The internal Tool loop can reuse a preceding response's Usage, so equal totals alone are insufficient to prove a current-call breakdown. Other cases keep existing aggregate behavior. The OpenAI module remains non-transitive and is not loaded for unsupported native Usage types.

For the measured response, supplied input 1,000 includes cache reads 400 and supplied output 500 includes reasoning 200. The same observation carries exclusive Langfuse buckets 600 / 400 / 300 / 200, total 1,500. Langfuse 4.97.0 read-back for both Spring AI versions asserted each field, not just total. The enclosing standard OTel counts are not changed for valid supplied values. Malformed details are omitted without subtraction, and known missing counts are not filled with the framework's normalized zero. No rates are configured on the synthetic model, so this does not establish pricing or billing accuracy. Streaming breakdowns and LangChain4j provider breakdowns have not been verified in these rows.

See [sanitized two-version read-back](evidence/native-model-usage-langfuse-4.97.0.jsonl).
