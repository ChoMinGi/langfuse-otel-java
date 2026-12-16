# Roadmap

The current release is **0.2.3**. Development is on `0.2.4-SNAPSHOT`.
The 0.2.x line remains production preview for Spring Boot 3 and Spring AI 1.

## In review

These changes are drafts. Neither is part of 0.2.3. Follow the linked pull requests
for the latest implementation and test results.

| Work | What to verify |
| --- | --- |
| [Reuse Spring AI observations](https://github.com/ChoMinGi/langfuse-otel-java/pull/46) | A single model call should produce one generation when the application already exports Spring AI spans. Check context, capture settings, and redaction. |
| [Trace tool workflows](https://github.com/ChoMinGi/langfuse-otel-java/pull/47) | In a loop managed by the application, correlate tool calls with their model requests without changing how the tools run. Check retries, parallel calls, and direct returns. |

The second draft builds on the first. Token counts in Spring AI’s internal tool loop
are a separate question. In one [reproduction](https://github.com/ChoMinGi/langfuse-otel-java/blob/71104b6f6b641d30fa77645faf9bff3f441693a6/docs/native-tool-usage-upstream-repro.md),
the second observation included usage from the first round. If you have comparable
numbers, join [the discussion about token totals](https://github.com/ChoMinGi/langfuse-otel-java/discussions/55).
Please share counts and versions only, without prompts, keys, or customer data.

## Where you can help

Each issue describes the change and how to check it. See [all open issues](https://github.com/ChoMinGi/langfuse-otel-java/issues)
for the current status. Questions in English or Korean are welcome.

| First contributions | Examples that need help |
| --- | --- |
| [Add Gradle Kotlin DSL dependencies](https://github.com/ChoMinGi/langfuse-otel-java/issues/49) | [Trace a local Ollama chat call](https://github.com/ChoMinGi/langfuse-otel-java/issues/52) |
| [Write a Korean first-trace walkthrough](https://github.com/ChoMinGi/langfuse-otel-java/issues/50) | [Preserve the parent across Java threads](https://github.com/ChoMinGi/langfuse-otel-java/issues/53) |
| [Test mismatched trace IDs and model names](https://github.com/ChoMinGi/langfuse-otel-java/issues/51) | |

To suggest something else, [share a use case](https://github.com/ChoMinGi/langfuse-otel-java/discussions/categories/ideas).
For setup and pull requests, see the [contributing guide](CONTRIBUTING.md).

## Released

| Version | Main changes | Details |
| --- | --- | --- |
| 0.2.0 | SDK ownership, capture policies, async adapters, and health reporting | [Changelog](CHANGELOG.md) |
| 0.2.1 | JDK proxy annotations, sampling fixes, and dependency updates | [Stabilization record](STABILIZATION-0.2.1.md) |
| 0.2.2 | Explicit observations with independent span/scope lifetimes | [API guide](OBSERVATION-API.md), [release record](RELEASE-0.2.2.md) |
| 0.2.3 | Jackson update and narrower optional web dependencies | [Release record](RELEASE-0.2.3.md) |

All four releases are on Maven Central. Current API compatibility checks use 0.2.3 as the baseline.
The remaining Boot 3 web-framework limitations are documented in
[SECURITY.md](SECURITY.md#spring-62-web-framework-limitations).

## Spring Boot 4 adapter line — deferred

- Keep the current Maven coordinates and move the starter to Spring Boot 4 and Spring AI 2.
- Keep one framework generation per starter release. The core module remains framework-neutral.
- Prefer Spring AI observation hooks and LangChain4j listener/context hooks where they provide equivalent coverage.

This work has no release date yet. Existing automatic instrumentation and its framework CI remain
supported in 0.2.x.

## Before 1.0 RC

- Test outages, queue saturation, shutdown, and sustained load across more deployment/framework
  combinations. The [current load results](OBSERVATION-VALIDATION.md) cover one owned-core configuration.
- Add Spring AOT/GraalVM runtime hints and native-image tests before supporting native builds.
- Freeze the supported Java and framework matrix.
- Complete a threat model and external security review.
