# 0.2.4 release audit

GitHub verified the signature on [v0.2.4](https://github.com/ChoMinGi/langfuse-otel-java/releases/tag/v0.2.4).
The tag object `c91038a324169f664c13a2fc27270430a1c32822` points to
[`628c3236846e6c4925a506f82b9758b54fedf0e3`](https://github.com/ChoMinGi/langfuse-otel-java/commit/628c3236846e6c4925a506f82b9758b54fedf0e3).
The release uses OpenTelemetry 1.66.0 and checks API compatibility against 0.2.3.

## Release gates

| Check | GitHub Actions run |
| --- | --- |
| Release PR | [49831555070](https://github.com/ChoMinGi/langfuse-otel-java/actions/runs/49831555070) |
| Main at the tagged commit | [49832834161](https://github.com/ChoMinGi/langfuse-otel-java/actions/runs/49832834161) |
| Signed release and Central validation | [49928245222](https://github.com/ChoMinGi/langfuse-otel-java/actions/runs/49928245222) |
| Sustained load | [49832890961](https://github.com/ChoMinGi/langfuse-otel-java/actions/runs/49832890961) |
| Central publication | [49929715747](https://github.com/ChoMinGi/langfuse-otel-java/actions/runs/49929715747) |
| Public artifact verification | [49940669791](https://github.com/ChoMinGi/langfuse-otel-java/actions/runs/49940669791) |

The release matrix covered Core on Java 11, 17 and 21 and the starter on Java 17 and 21 with
Spring AI 1.0.9 and 1.1.8 and LangChain4j 1.0.0 and 1.18.0. Independent consumers, examples,
operational contracts, Javadoc, coverage, API compatibility, SpotBugs and dependency license checks passed.
Main skipped the optional shared-project export smoke. Both main and the release used independent
Docker read-back checks with Langfuse 4.41.0 for Core and 4.97.0 for framework integration.

The [Core and framework read-back results](0.2.4/readback-summary.json) cover the signed tag.
On main, the Core read-back verified a root, child and generation on each of four traces.
All 12 observations carried the full release commit and release `0.2.4`.

| API | Capture enabled | Capture disabled |
| --- | --- | --- |
| Explicit observations | `f4e532c1c77061a17720958a573110d9` | `210a636d109eb388c23c02e4977211c9` |
| Raw helpers | `682d325634d351eeeeda4c3b2bb98f34` | `b2a77ed89204cd681d588f485c29e1c1` |

Langfuse 4.97.0 recorded one generation and 8 tokens for both native sync and native streaming
in the controlled fixture. The same call with the default decorator layered over Spring AI
tracing produced two generations and 16 tokens. The application-managed tool case recorded
two model calls, one tool execution and 26 tokens. The framework gate also exercised eight
retrieval cases and checked OTLP authentication.

## Dependency scan

The main and signed release CycloneDX reports listed the same [96 package URLs](0.2.4/components.json).
[Trivy](0.2.4/trivy-summary.json) reported
zero HIGH or CRITICAL findings and three MEDIUM findings on this release graph.

| Component | Version | Advisory |
| --- | --- | --- |
| OpenTelemetry API | 1.66.0 | CVE-2026-118259 |
| Log4j API | 2.24.3 | CVE-2026-49844 |
| Spring Web | 6.2.19 | CVE-2026-59281 |

Applications should check their own resolved dependencies. See [SECURITY.md](../../SECURITY.md) for the supported versions and framework scope.

## Sustained load

The hosted Linux amd64 runner used Java 17.0.21.1+2, four processors, a 128–512 MiB heap and
32 producer threads offering 3,000 observations per second to a controlled OTLP receiver.
After a ten-minute warmup the harness measured 24 windows over 7,200.034 seconds.
The maximum divergence between wall and monotonic clocks was 1 ms.

| Receiver | Observations | Failed exports (spans) | Queue drops | Recording p99 across windows |
| --- | ---: | ---: | ---: | ---: |
| Normal, 60 min | 10,800,000 | 0 | 0 | 13.399–21.167 µs |
| HTTP 503, 30 min | 5,400,000 | 115,200 | 5,274,048 | 15.863–19.567 µs |
| 200 ms delay, 30 min | 5,400,000 | 0 | 887,040 | 16.479–21.183 µs |

Of 21,600,000 observations, 15,323,712 were accepted including drain, 115,200 failed on export
and 6,161,088 were dropped by the bounded queue. All losses occurred during injected outages
or slow responses. Recording latency excludes pacing, network transfer and flushing.
These figures describe the controlled receiver setup only. Idle JVM threads stayed at 53,
post-GC heap ranged from 11.25 to 14.84 MiB and all 768 sampled ended observations were collectible.

[Raw measurements](../../experiments/core-operations/evidence/2026-12-17-release/load-soak.json) and
[summary](../../experiments/core-operations/evidence/2026-12-17-release/load-soak-summary.json).

## Public artifacts

Central deployment `937bbe5e-d220-4656-8227-a49087aaf3cb` reached `VALIDATED` with automatic publication off.
The publication workflow submitted it once. The first two polling intervals timed out while
Central reported `PUBLISHING`. The third check observed `PUBLISHED` on 2026-12-17 at 00:22:15 UTC
and verified the three public POMs. The release bundle was never uploaded again.
The earlier [upload attempt](https://github.com/ChoMinGi/langfuse-otel-java/actions/runs/49835464850)
returned HTTP 401. A [subsequent run](https://github.com/ChoMinGi/langfuse-otel-java/actions/runs/49927650039)
stopped on HTTP 429 during dependency resolution. Neither created a deployment.

A fresh Maven repository restricted to the public Central mirror resolved
[Core](https://central.sonatype.com/artifact/io.github.chomingi/langfuse-otel-core/0.2.4) and
[the starter](https://central.sonatype.com/artifact/io.github.chomingi/langfuse-otel-spring-boot-starter/0.2.4).
The Spring AI, LangChain4j, Core prompt and Core observation consumers and both standalone
examples passed all 18 tests against these artifacts without installing the reactor.

The public Core JAR matched the one used for the two-hour run. Its SHA-256 is
`021042cd4ec6fa67d4937c3cebd696294d0d3d9e7c6813e40f24d9a51055e2f2`.
All ten public files passed checksum and detached signature checks against fingerprint
`4772295BF86379CE1D06367065829ECFDDE6A022`. The public CycloneDX component list matched the release scan.
