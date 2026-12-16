# Roadmap

For the latest published version, see [Maven Central](https://central.sonatype.com/artifact/io.github.chomingi/langfuse-otel-core).
The 0.2.x line remains production preview for Spring Boot 3 and Spring AI 1.

## Included in 0.2.4

| Work | What landed |
| --- | --- |
| [Native Observation Adapter](https://github.com/ChoMinGi/langfuse-otel-java/pull/46) | Opt-in reuse of Spring AI spans, with Langfuse metadata and capture controls. |
| [Tool Calling](https://github.com/ChoMinGi/langfuse-otel-java/pull/47) | Trace application-managed tool rounds with verified provider IDs without taking over execution. |
| [RAG](https://github.com/ChoMinGi/langfuse-otel-java/pull/57) | Map verified search observations to `RETRIEVER` without a second search span. |
| [Rich Model Telemetry](https://github.com/ChoMinGi/langfuse-otel-java/pull/58) | Distinguish request and response models, preserve verified token details, and opt in to structured native messages. |
| [CI hardening](https://github.com/ChoMinGi/langfuse-otel-java/pull/60) | Verify and share the Maven distribution; isolate and reuse dependency caches without lowering test gates. |
| [Cross-thread tracing example](examples/cross-thread-trace/) | Pass the parent context to a Java executor and verify the parent link on success and failure ([#64](https://github.com/ChoMinGi/langfuse-otel-java/pull/64)). |

See the [changelog](CHANGELOG.md#024) and [0.2.4 readiness record](docs/verification/RELEASE-PREP-0.2.4.md).
Spring AI 1.x's [internal tool-loop usage limitation](README.md#native-spring-ai-observation-opt-in)
remains: the adapter does not infer per-call values from upstream cumulative usage.

## Next: Streaming Observability (P1-4)

- Separate first chunk from the first actual response token, and measure native-mode timing only
  where both boundaries can be observed.
- Verify completion, error, cancellation, timeout, retry, and resubscription without double-counting
  usage or leaving spans open.
- Check parent context, streaming tools, concurrent and long-lived streams, and memory overhead.
- Keep application execution and retry policy unchanged. Existing Decorator timing is not evidence
  of equivalent Native behavior.

## Where you can help

Each issue describes the change and how to check it. See [all open issues](https://github.com/ChoMinGi/langfuse-otel-java/issues)
for the current status. Questions in English or Korean are welcome.

| First contributions | Examples that need help |
| --- | --- |
| [Add Gradle Kotlin DSL dependencies](https://github.com/ChoMinGi/langfuse-otel-java/issues/49) | [Trace a local Ollama chat call](https://github.com/ChoMinGi/langfuse-otel-java/issues/52) |
| [Write a Korean first-trace walkthrough](https://github.com/ChoMinGi/langfuse-otel-java/issues/50) | |
| [Test mismatched trace IDs and model names](https://github.com/ChoMinGi/langfuse-otel-java/issues/51) | |

To suggest something else, [share a use case](https://github.com/ChoMinGi/langfuse-otel-java/discussions/categories/ideas).
For setup and pull requests, see the [contributing guide](CONTRIBUTING.md).

## Released

| Version | Main changes | Details |
| --- | --- | --- |
| 0.2.0 | SDK ownership, capture policies, async adapters, and health reporting | [Changelog](CHANGELOG.md) |
| 0.2.1 | JDK proxy annotations, sampling fixes, and dependency updates | [Stabilization record](docs/verification/STABILIZATION-0.2.1.md) |
| 0.2.2 | Explicit observations with independent span/scope lifetimes | [API guide](docs/OBSERVATION-API.md), [release record](docs/verification/RELEASE-0.2.2.md) |
| 0.2.3 | Jackson update and narrower optional web dependencies | [Release record](docs/verification/RELEASE-0.2.3.md) |

All four releases are on Maven Central. Current API compatibility checks use 0.2.3 as the baseline.
The remaining Boot 3 web-framework limitations are documented in
[SECURITY.md](SECURITY.md#spring-62-web-framework-limitations).

## Later: Framework Compatibility (P1-5)

- Keep the current Maven coordinates and move the starter to Spring Boot 4 and Spring AI 2.
- Keep one framework generation per starter release. The core module remains framework-neutral.
- Prefer Spring AI observation hooks and LangChain4j listener/context hooks where they provide equivalent coverage.

Validate the Spring Framework 7 / Spring Boot 4 / Spring AI 2 combination and LangChain4j hook
coverage before claiming support. Keep compatibility checks for supported 0.2.x versions.
There is no release date for the new adapter line.

## Before 1.0 RC

- Test outages, queue saturation, shutdown, and sustained load across more deployment/framework
  combinations. The [current load results](docs/verification/OBSERVATION-VALIDATION.md) cover one owned-core configuration.
- Add Spring AOT/GraalVM runtime hints and native-image tests before supporting native builds.
- Freeze the supported Java and framework matrix.
- Complete a threat model and external security review.
