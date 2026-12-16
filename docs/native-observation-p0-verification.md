# Spring AI native Observation P0 verification

Verified on the Mingi MacBook on 2026-12-14 (JDK 17). The starting point is GitHub main
`ccc44b082885a95d5decd5e65217d3230663b3bd`. The initial checkout was on a clean docs branch.
Local main had 8 unique commits and was 134 commits behind origin/main; neither checkout was changed.

## Reproduction and trace shape

`SpringAiNativeObservationTest` sends exactly one request for each branch through the actual
Spring AI OpenAI client, backed by a synthetic local HTTP/SSE response. Before the adapter, the
count assertion expected 1 model span and received 2. The same app SDK and Micrometer OTel tracer
were used for both paths.

```text
Before, Spring AI Observation plus the old starter:
request-root
└─ openai.chat  (starter)
   └─ chat gpt-4o  (Micrometer)

After, explicit langfuse.spring-ai.instrumentation=native:
request-root
└─ chat gpt-4o  (Micrometer, Langfuse GENERATION)
```

Langfuse Observations API v2 read-back, on the repo-pinned Docker 4.0.0-rc.2 and on a separate
Docker 4.11.0 run, agreed:

| Setup | Generations | Input tokens | Output tokens |
| --- | ---: | ---: | ---: |
| Official Spring AI + shared OTLP exporter only | 1 | 5 | 3 |
| Official Spring AI + existing default starter | 2 | 10 | 6 |
| Native mode, synchronous | 1 | 5 | 3 |
| Native mode, completed stream | 1 | 5 | 3 |

Existing legacy Spring AI and LangChain4j Docker tests also passed on 4.0.0-rc.2. Native mode
preserves the SDK and trace/parent IDs, and explicitly adds response model, token usage and
observation type. Basic tracing alone already works with the official integration: the value of
this adapter is Langfuse context and controlled/redacted input, output and exception details on
the same trace, rather than a second trace pipeline. No TTFT parity is claimed for native mode.

## Compatibility and privacy

- Public Core and starter API compatibility gates passed against 0.2.3 on Spring AI 1.0.9 and
  1.1.8 (each: 370 passed, 3 skipped; opt-in Docker test runs separately). Existing coverage
  thresholds passed unmodified. No changes to Core source or existing default instrumentation.
- New checks cover successful SSE completion, upstream streaming HTTP error (default and redacted
  payloads), cancellation without partial output, 12 concurrent requests without context mix,
  external SDK usable after Spring context closes, and disabled/rejected/redacted/truncated
  content for model and tool spans. Native log/capture switches that can bypass the policy are
  rejected; framework logging outside Observation still needs application log filtering.
- Both Docker runs used a disposable project, TLS, OTLP/HTTP Basic authentication and
  `x-langfuse-ingestion-version: 4`. No credentials or real prompt data left the local test system.
  The current [Langfuse OTLP guide](https://langfuse.com/integrations/native/opentelemetry)
  also documents Bearer plus `langfuse-project-id`; Bearer was not exercised in those two baseline runs; see the 4.97.0 gate below. Langfuse Cloud was not tested.
  GitHub's latest release was 4.98.0, but Docker Hub and GHCR returned no manifest when tried
  with 4.98.0 and 4.98. Do not treat the verified versions as proof of 4.98.0 runtime compatibility.

Re-run the pinned fixture with `bash e2e/langfuse-docker/run.sh`. A second version was tested
using the same fixture with web and worker image pins adjusted in a disposable copy, not in
this branch. The baseline was local-only. The P0 review branch is not a release.

## Langfuse 4.97.0 release gate

Reproduce with `LANGFUSE_E2E_VERSION=4.97.0 bash e2e/langfuse-docker/run.sh`.
The fixture verifies web and worker digest labels, runs the legacy consumer tests, and
repeats the native comparison through Observations API v2. It produced the same counts as
the first comparison. The [4.97.0 JSONL evidence](native-observation-p0-evidence-4.97.0.jsonl)
includes the trace IDs and each observation's ID, parent, usage, and masking result.
The [separate authentication evidence](native-observation-p0-auth-4.97.0.json) records
both successful exporter trace IDs, negative HTTP statuses and the mismatch routing outcome.

- Valid Basic and Bearer both ingest. Incorrect Basic and Bearer secrets return **401**,
  and the rejected trace has **zero** readable observations.
- A valid project-bound Bearer key with a different project header returns **200** and
  ingests into **the key's bound project**, not the ID supplied in the header. This
  is deliberate in [Langfuse 4.97.0's project resolution](https://github.com/langfuse/langfuse/blob/730fc7eacaab1fb71f8f591c1b5ff67aca560a31/web/src/features/public-api/server/enforceAuth.ts#L234-L263).
  The library does not guarantee server-side rejection on an ID mismatch and does not
  fall back from Bearer to Basic. The boundary test uses a project-bound key and an
  intentionally unknown project ID; it does not cover organization-bound keys.
- No Langfuse Cloud account or real model provider was used. 4.97.0 is the requested release gate.

## Follow-up checks

`91d677c` is the first verified adapter baseline and remains in the branch history.
The follow-up adds request-by-request evidence (see the JSONL snapshots; Docker is disposable,
so the trace IDs are evidence, not permanent trace-view links). To reproduce, run the Docker
script and retain the lines prefixed with `P0_EVIDENCE`. Each includes trace and parent
observation IDs, generation and observation counts, provider usage, and the masking verdict,
without saving raw input, output, or credentials.

The extra lifecycle checks distinguish two HTTP attempts from one span per attempt:
successful streaming, two subscriptions, retry after provider error, downstream timeout
and explicit cancellation are covered. On an asynchronous retry, Spring AI expects the
request Observation to be present in the Reactor context; the fixture makes that explicit
using Micrometer's existing context key. User/session and input capture are compared across
12 concurrent requests. The synthetic failure fixture covers both a throwing redactor and
a throwing span exporter without changing the model response.

The OTLP wire fixture decodes the entire protobuf request and checks resource, instrumentation
scope, spans, events and status for unredacted synthetic markers. This does not cover a second
agent/tracing exporter, or independent Spring AI application logs.

Skipped in the regular reactor: the Docker read-back test needs its opt-in flag and is
executed by the Docker fixture. Two LangChain4j streaming cancellation tests require
`PartialResponseContext`, absent in the default LangChain4j 1.0.0 dependency; the 1.18.0
matrix enables them. The opt-in native mode fails startup on a no-op/missing observation
registry or explicit disabled tracing or GenAI observation configuration. It does not
silently fall back to a second tracing pipeline, and existing decorator mode remains unchanged.

The auth Docker test is also gated behind an explicit fixture flag for 4.97.0; it is
not counted as passed by local `mvn verify` alone.

## Final local regression

| Stack | Passed | Skipped |
| --- | ---: | ---: |
| Spring AI 1.0.9 / LangChain4j 1.0.0 | 380 | 4 |
| Spring AI 1.1.8 / LangChain4j 1.18.0 | 382 | 2 |

Both runs passed the existing coverage thresholds and japicmp source/binary compatibility
against 0.2.3. The two skipped tests common to both rows are the separately exercised
4.97.0 Docker tests. The two additional skips in the default row are the LangChain4j
1.18 cancellation regressions; both ran in the second row.

## Draft PR CI follow-up

The Java 17 / Spring AI 1.1.8 failure in GitHub CI #116 occurred while the test
counted HTTP request batches, after only one had been observed. That count is not
an OTLP guarantee. The wire fixture now places its batch processor ahead of the
in-memory observer, waits for force-flush and checks the decoded root and model
span IDs, trace membership, parent link and redaction regardless of batch count.
The previously failing test passed eight consecutive local runs on Java 17 with
Spring AI 1.1.8 and LangChain4j 1.18.0. The baseline commit remains unchanged.

The starter rejects unknown `langfuse.spring-ai.instrumentation` values instead of
silently disabling both modes. The default remains `decorator`.

Use the GitHub **Docker E2E** workflow to select a pinned version. Ordinary PR CI and
the release quality gate call this workflow with 4.97.0; the latter targets the
resolved release commit and does not give that job publish credentials. The workflow
keeps only the sanitized comparison/authentication evidence as an artifact.
