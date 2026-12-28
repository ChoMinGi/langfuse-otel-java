# Spring AI native RAG observation (P1-2)

In **0.3.0**, managed native embedding observations set
`langfuse.observation.type=embedding` explicitly. Filter for `EMBEDDING` when reviewing
embedding usage separately from chat. The earlier read-back results below describe the
original implementation, which grouped these calls under `GENERATION`. The updated
live test requires `EMBEDDING` and checks its input tokens separately.
 
With [per-call usage validation](spring-boot.md#per-call-openai-usage) enabled,
the local RAG fixture now records 8 + 8 chat tokens and keeps 3 embedding tokens
separate. The previous 8 + 16 result below is still the default control. The
live read-back test includes both configurations.

The comparison starts at P1-1 commit `71104b6f6b641d30fa77645faf9bff3f441693a6`. All provider traffic in the fixture uses loopback and synthetic coupon documents. The starter neither changes application requests nor installs an exporter, proxy, global Reactor hook or retrieval engine.

| Native boundary | Spring AI 1.0.9 and 1.1.8 | What the starter does |
| --- | --- | --- |
| ChatClient / Advisor | Native observations around the framework calls. The 1.1 ChatClient builder adds an Advisor convention parameter. | Preserve native hierarchy and use the existing exception capture policy at both boundaries. No new type or span. |
| QuestionAnswerAdvisor | Executes native VectorStore search and injects document text into the model request. | Reuse the search span underneath the Advisor. |
| RetrievalAugmentationAdvisor and VectorStoreDocumentRetriever | The Advisor invokes query transformation and document postprocessing; the retriever delegates to VectorStore. | No extra retriever span for the same search. No synthetic transform, postprocessing, or guardrail span. |
| VectorStore | The default convention emits query and filter as high-cardinality values. The search context owns the request and result. Embedding occurs within the search on the fixture store. | Only the native `query` operation is marked `retriever`. Add and delete remain native database spans. Use the native span's elapsed time. |
| Embedding / Generation | Observed by Spring AI; no new spans from this change. | Existing P0/P1-1 semantics stay unchanged, including the documented limitation on provider-round Usage from Spring AI's internal tool execution loop. |

## Local proof and capture boundary

Both versions reproduced the same failure before the implementation: a real ChatClient → QuestionAnswerAdvisor → SimpleVectorStore → OpenAiEmbeddingModel / OpenAiChatModel workflow exported the raw search query and filter with official instrumentation alone and with the P1-1 starter loaded. One search, one embedding request and one model request already existed in the parent/child trace. The native Adapter reuses that structure instead of creating a second retrieval.

The native handler removes Spring AI's raw query/filter/documents tags prior to Micrometer's span tagging. It records the actual returned document count on success (including zero), and no count on failure. Input capture is opt-in and redacts the search text. Output capture is opt-in and redacts a projection of document ID, text and any finite score actually returned by the store. It does not export filter expressions, vectors, arbitrary document metadata, or rank inferred from ordering. Content redactor failure omits content. Search, Advisor and ChatClient errors use the same exception policy rather than Micrometer's raw exception recording. No use of provider tokens from the retrieval step is added.

The test posts and decodes actual OTLP protobuf to inspect names, attributes, events and status across the trace. Streaming-parent continuity requires application-level Reactor context propagation (for example Boot's automatic mode); the starter does not override it. Spring AI application logs (including SimpleVectorStore logging a seeded document ID), custom conventions or handlers that label sensitive data with other keys, and independently installed exporters/instrumentations are outside this boundary. Native mode rejects the known Spring vector-store response logging switch, rather than allowing it to emit raw text alongside the policy.

## Reproduce

On Java 17, run serially for `1.0.9` and `1.1.8`:

```sh
./mvnw -B -ntp -Dspring-ai.version=1.0.9 clean verify
./mvnw -B -ntp -Dspring-ai.version=1.1.8 clean verify
./mvnw -B -ntp -Pquality,release -Dgpg.skip=true -DskipTests -Djacoco.skip=true -Dmaven.javadoc.skip=true clean verify
```

The Docker runner (`LANGFUSE_E2E_VERSION=4.97.0 ./e2e/langfuse-docker/run.sh`) queries every observation for each synthetic trace, not just the expected type. It checks native IDs and parent links; exactly one RETRIEVER and one query; the exact result-count field; masked document ID, text, and score when captured; result count zero on an empty search; no count and an error level on failed retrieval; and omission of unredacted strings, including in the status message. It records sanitized observation names, types, IDs, parents, and generation usage for each completed case. Local loopback OTLP success does not prove the Langfuse receiver persists these fields as expected.

## Verification status

On the Mac mini (Java 17), both Spring AI versions passed the reactor's clean verify including coverage, Javadoc, packaged-starter manifest and API compatibility, and quality/release produced the license report, SpotBugs reports and aggregate CycloneDX SBOM. Both targeted suites also cover the combined case: one retrieval, one embedding request, two model requests, one tool execution, and no raw captured fixture data. It intentionally does not claim that Spring AI's default internal tool loop provides per-provider-turn Usage.

Java 11/21 and the full remote consumer matrix are not covered by the local run. See the Docker read-back below. The Docker test is disabled in local Maven unless explicitly opted in; the existing CI gates remain required.


## Comparison and resume checkpoint

| Behavior | Official Spring AI | P1-1 (71104b6) | P1-2 |
| --- | --- | --- | --- |
| Single synthetic RAG query | One native search | Same native search; no RAG-specific handler | Reuses that same search; enriches it as a retriever |
| Query and filter with capture disabled | Raw convention attributes present | Raw convention attributes present | Omitted in the full decoded loopback OTLP |
| Result count and documents | No Langfuse-specific RAG projection | No Langfuse-specific RAG projection | Count on success; opted-in and redacted document ID, text, and finite score |
| Internal tool loop | Spring AI can report cumulative Usage per observation | Does not correct the upstream accumulation | Unchanged. The combined RAG fixture runs one search and one tool with two model requests. Actual generation usage is 8 + 8; the current internal-loop observations report 8 + 16. |


## Langfuse 4.97.0 read-back

The pinned disposable Docker runner passed on Apple Silicon with Java 17 and Spring AI 1.0.9. The eight traces are in [sanitized read-back evidence](evidence/native-rag-workflow-langfuse-4.97.0.jsonl). The comparison uses the same provider fixture and receiver: official instrumentation alone, the P1-1 handler set (the test-only context removes the two P1-2 handlers), and P1-2. The two baseline traces have raw synthetic search query and filter attributes; P1-2 omits them. All three default workflows keep the same six-span topology. ChatClient, Advisor, and its call boundary are SPANs. The one VectorStore query changes from SPAN to RETRIEVER; embedding is its child. Langfuse 4.97.0 classifies native embedding as GENERATION, so the verification separates it by its native span ID from chat generations. No additional spans were created for retrieval.

Default capture and a failing Redactor both left Retriever input/output empty. Opted-in capture returned the redacted document ID and text and a cosine score of 1.0 for identical fixture vectors. Empty search has a zero result count and no error; failed retrieval has ERROR and no result count. No raw fixture secrets were read back in any P1-2 observation, including the failure status message. The separate loopback verifier also checks the entire decoded OTLP payload for the fixture query, filter, document body and metadata, and canary embedding values.

The combined flow stored one RETRIEVER, one TOOL, two chat GENERATIONs and one embedding GENERATION. The internal Spring AI loop reported 24 chat tokens for 16 provider chat tokens, independent of the 3 embedding tokens. The standalone P1-1 explicit-loop check passed in the same runner with actual per-call usage (26 tokens in its separate fixture). P1-2 does not change either execution path or guess how much to subtract.

## Java 17 streaming regression follow-up

CI #127's Java 17 / Spring AI 1.1.8 log showed the Retriever parent missing from a **finished** span snapshot. The latest available Java 17 / 1.0.9 job log showed Maven Central 429 before tests. On Java 17 locally, the unchanged test failed 3 of 30 runs on **each** Spring AI version, paired with LangChain4j 1.0.0 and 1.18.0 respectively.

The [sanitized timing traces](evidence/rag-stream-terminal-order-java17.jsonl) preserve all eight early-snapshot failures in a separate instrumented run (4 of 30 per version). In every failure, the missing Advisor span appeared in the completed trace with exactly the Retriever's parent ID and the same trace ID. The records distinguish downstream terminal delivery, return from the blocking subscriber, a Micrometer stop callback, and the SDK onEnd witness after synchronous in-memory registration. The timestamp called snapshot check is taken after reading and inspecting the snapshot, so an exporter callback timestamp can precede that check while still being absent from the earlier snapshot. The final SDK witness is not a timestamp for the beginning of SDK end dispatch.

This is a test-only fix: wait for the six expected spans to be queued for OTLP and registered in memory using a bounded completion barrier. Restore the previous Reactor propagation and ObservationRegistry settings after completion. Keep the original retrieval, parent, trace and redaction assertions and compare the six actual OTLP Span IDs to the snapshot. Both versions passed 30 of 30 targeted repetitions. To repeat, temporarily change the single stream test's @Test to @RepeatedTest(30) in an isolated checkout and select the method with Maven Surefire using the same version pairs.

Three additional instrumented fixed runs per version record distinct SDK onEnd entry and the post-exporter callback, alongside the Micrometer stop callback. Each recorded Retriever parent reached SDK onEnd and the in-memory exporter before the completion barrier released, and all six spans were present in the decoded OTLP payload. Micrometer stop callback ordering is recorded as observed rather than treated as the start of the stop call.
