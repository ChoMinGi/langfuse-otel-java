# Changelog

## [Unreleased]

## [0.3.1] - 2027-01-02

This maintenance release updates Spring compile dependencies and preserves the
Boot 3 Actuator health contract. Applications keep control of their Spring versions.

### Fixed

- Keep the original request as the parent of each generation when a Boot 3 Spring AI
  decorator resubscribes to the same `ChatModel.stream(prompt)` publisher during
  completion or early cancellation. This covers `repeat`, `repeatWhen`,
  `take(1).repeat` and `next().repeat`. For a new `ChatClient` request,
  [pass the parent explicitly](docs/spring-boot.md#resubscribing-to-spring-ai-streams).

### Security

- Compile shared Spring APIs against Boot 4.2.1 and Framework 7.1.1. Keep the
  Boot 3 Actuator health interface and health settings. This removes the four
  [0.3.0 aggregate findings](SECURITY.md#boot-3-dependency-review-for-030).
  Boot 3 applications still need their own [Spring updates](SECURITY.md#boot-3-host-checks-for-031).
- Update managed embedded Tomcat and the Boot 3 web samples to 10.1.63.
- Compare Web MVC and Actuator runtimes with and without each starter in CI.
  Use the [application check](consumer-tests/host-security/README.md) to scan your own Maven module.

## [0.3.0] - 2026-12-28

This version includes the fixes planned for 0.2.5. See the [0.3 migration guide](docs/MIGRATION-0.3.md).

### Changed

- The Boot 3 starter now uses the application's Spring Boot and Spring Framework
  dependencies. If it previously supplied your entire Boot stack, add a Boot
  starter under your own BOM. AspectJ remains included. See [host patch requirements](SECURITY.md).
- Boot 3 WebFlux request capture now reads only application-supplied exchange
  attributes to avoid triggering principal or session lookups. If you enabled
  either ID, [migrate before upgrading](docs/MIGRATION-0.3.md#migrate-boot-3-webflux-request-ids)
  or the ID will be omitted. Servlet capture is unchanged.

### Added

- Add `langfuse-otel-spring-boot4-starter` for Spring AI 2 and native observations.
  With credentials, Boot 4 `auto` enables filtered export. Choose `external` if a
  Collector already forwards your traces to Langfuse. Boot 3 keeps its existing default.
- Use `langfuse.otel-mode=additional` to export filtered AI spans and their local
  ancestors alongside the Boot tracing pipeline. The exporter remembers up to
  4,096 local parent IDs for 60 seconds across batches.
- Configure host-managed OTLP export through the Core builder with the existing
  endpoint validation, Basic or Bearer authentication, and v4 ingestion headers.
  See [Boot 3 and 4 configuration](docs/spring-boot.md#boot-3-and-4-in-030).
- Opt in to per-call OpenAI chat usage validation on Boot 3 in Spring AI native mode with
  `langfuse.spring-ai.usage-validation=true`. Use verified provider counts for the
  existing model span while preserving the application's cumulative response.
  See [the setup and limitations](docs/spring-boot.md#per-call-openai-usage).
- Expose the first owned SDK shutdown outcome through
  `LangfuseOtel.getStatus().getShutdownState()`, independently of explicit flush results.

### Fixed

- Keep native Spring AI observation metadata scoped to the selected parent.
- Skip content inspection for non-recording model decorator spans while preserving
  record-only observations.
- Record streaming completion start on the first non-empty text in Spring AI and
  LangChain4j chat decorators. Preserve whitespace and leave textless streams unset.
- Use the operation name for anonymous model spans with no usable model name.
  Keep reported zero token counts and omit negative counts.
- Mark embedding observations explicitly as `embedding`. Review dashboards that previously
  included these calls under `GENERATION`.
- Skip new flush requests once SDK shutdown starts. A late call to `flush()` preserves
  the last flush result ([#80](https://github.com/ChoMinGi/langfuse-otel-java/pull/80)).
- Skip Core content capture, redaction and exception processing for spans that are no
  longer recording ([#81](https://github.com/ChoMinGi/langfuse-otel-java/pull/81)).
- Render deep exception chains without recursion. When custom redaction would receive
  an incomplete stack trace, omit the stack detail and keep the error status and type
  ([#82](https://github.com/ChoMinGi/langfuse-otel-java/pull/82)).
- Keep metadata set with `LangfuseContext.makeCurrent(...)` isolated when an independent
  OpenTelemetry callback runs on the same thread. Child spans in the original request
  still inherit its overrides.
- Keep Spring AI streaming attempts under the original request when `retry()` resubscribes
  to the same stream during an asynchronous error callback. An explicit OpenTelemetry
  parent in Reactor Context still takes precedence.
- Snapshot tags passed to `LangfuseTrace.tags(...)` and `LangfuseContext.setTags(...)` so reusing
  an array cannot change tags already recorded for another request. `LangfuseContext.getTags()`
  now consistently returns an unmodifiable list.
- Apply managed context changes when an observation starts. After `LangfuseContext.clear()`,
  implicit observations omit the cleared routing fields. Explicit parents retain their snapshot.
- Keep trace setters on a no-op client from changing the active trace's user, session, tags,
  or other metadata. A real client with sampling disabled still shares the active trace state.

## [0.2.4] - 2026-12-17

### Added

- Opt-in Spring AI Native Observation Adapter reuses existing spans and preserves the application's SDK ownership and trace hierarchy ([#46](https://github.com/ChoMinGi/langfuse-otel-java/pull/46)). Standalone OTLP also supports Bearer with Project ID; Basic remains the default.
- Application-managed Spring AI tool rounds can correlate verified provider Tool Call IDs without taking over execution ([#47](https://github.com/ChoMinGi/langfuse-otel-java/pull/47)). Native RAG reuses the query span as a Langfuse `RETRIEVER` ([#57](https://github.com/ChoMinGi/langfuse-otel-java/pull/57)).
- Rich model telemetry separates requested and returned models, preserves verified OpenAI cached and reasoning token breakdowns without adding them twice, and supports opt-in structured native messages ([#58](https://github.com/ChoMinGi/langfuse-otel-java/pull/58)). See the [validation guide](docs/rich-model-telemetry.md) for supported paths and limits.

### Fixed

- Keep missing usage distinct from an explicit zero and preserve the default requested model when call options omit it.
- Prevent managed native ChatClient telemetry from exporting the raw conversation ID without changing ChatMemory or explicitly configured Langfuse identity. Content capture stays off by default.

### Build and CI

- Verify and reuse a shared Maven distribution and isolate task/version dependency caches ([#60](https://github.com/ChoMinGi/langfuse-otel-java/pull/60)). Supply-chain and framework read-back checks remain in CI.

### Documentation and examples

- Added Gradle Kotlin DSL installation snippets for Core and the starter ([#63](https://github.com/ChoMinGi/langfuse-otel-java/pull/63)).
- The [cross-thread tracing example](examples/cross-thread-trace/) shows how to pass a parent context to a Java executor. It runs on Java 11+ without credentials and checks the trace ID and parent span ID for both successful and failed tasks. Thanks to [@NeonKern3l](https://github.com/NeonKern3l) for [#64](https://github.com/ChoMinGi/langfuse-otel-java/pull/64).

### Known limits

- Spring AI 1.x's internal tool loop can report cumulative usage on a later model observation. The adapter does not subtract or estimate usage; totals across those observations may overcount. Use the [application-managed recipe](docs/native-tool-observability.md) for verified per-round reporting.
- Native first-token timing and broader streaming lifecycle coverage are P1-4 work. The synthetic Langfuse cost read-back is not a provider billing comparison.

## [0.2.3] - 2026-10-18

### Fixed

- Update Jackson to 2.21.8 in the library, examples, consumers and operational fixtures.
- Replace optional web server starters with the `spring-web`, Servlet and Reactor APIs used by
  the filters. The library no longer resolves unused Spring MVC/WebFlux server modules;
  applications still own and must patch their web framework dependencies.
- Print blocking dependency findings in quality CI and reject malformed scanner output.
- Verify published Central coordinates through public POMs when resuming publication; retain
  validation-time coordinate checks before publishing and allow up to 30 minutes for synchronization.

### Security scope

- The published library dependency graph has no HIGH/CRITICAL findings in the 2026-10-18 scan.
  Boot 3 web examples and the WebFlux compatibility-test dependency still use affected Spring 6.2.19
  modules. See [SECURITY.md](SECURITY.md#spring-62-web-framework-limitations) for applicability and
  supported upgrade paths. No suppression rules or severity downgrades were introduced.

## [0.2.2] - 2026-09-25

### Added

- Add an opt-in `LangfuseObservation` API with explicit parent/snapshot selection, Scope-independent
  lifetime, policy-controlled input/output, model/usage/metadata attributes and one terminal transition
  across `end`, `fail` and `cancel`. Existing fluent wrappers and starter defaults remain available.
- Add a Java 11 observation consumer and CI coverage, including asynchronous completion and external SDK ownership.
- Add owned-pipeline fault/retention checks to CI and an opt-in sustained-load workflow with clock validation,
  bounded measurement storage and preserved operational evidence.
- Gate releases on Langfuse 4.41.0 observation read-back with the exact commit and artifact version.

### Changed

- Update OpenTelemetry to 1.66.0, including the observation consumer and SDK testing fixture.

- Prepare exception details separately from span mutation so the observation API runs redactors outside
  its lock and propagates fatal instrumentation errors. Legacy helper capture behavior is preserved.

### Fixed

- Keep CycloneDX SBOM generation enabled when the Central publishing extension skips Maven deploy;
  exercise the release profile in quality CI so a missing SBOM fails before upload

## [0.2.1] - 2026-09-21

### Fixed

- Make the Docker E2E truststore copy writable when the JDK ships read-only `cacerts`, and
  preserve keytool error output for CI diagnosis
- Resolve `@ObserveGeneration` on the most-specific bridged implementation method for JDK proxies,
  including final implementations and generic reactive return types; preserve one observation when
  annotations take precedence over Spring AI or LangChain4j automatic instrumentation
- Warn about non-proxyable model types before skipping automatic instrumentation for explicit annotations
- Owned OpenTelemetry pipelines explicitly sample all library spans, including when the upstream
  parent is unsampled; external pipelines retain the application's sampling policy

### Changed

- Prepare `0.2.1` and check source/binary API compatibility against published `0.2.0`
- Patch Netty to `4.1.138.Final` and Tomcat embed artifacts to `10.1.59` on the Boot 3 line;
  examples and Boot consumer tests use the same overrides
- Enable Maven dependency update PRs with grouped patch updates

### Added

- Disposable Docker Langfuse E2E for both framework consumers, including OTLP ingestion and
  Observations API v2 read-back, plus a manual CI workflow

## [0.2.0] - 2026-07-26

### Added

- Explicit `auto`, `external`, and `standalone` OpenTelemetry ownership modes
- Safe-by-default content and exception capture policies with independent redactors and limits
- Immutable request metadata propagation through OpenTelemetry and Reactor contexts
- Completion-aware `@ObserveGeneration` support for `CompletionStage`, `Mono`, and `Flux`
- Provider-facing Reactor and LangChain4j context adapters for owned scheduling boundaries
- Type-preserving automatic model proxies with provider extension-method delegation
- Immutable runtime status plus optional Actuator health and Micrometer signals
- Reproducible artifacts, a checksum-pinned Maven Wrapper, and release gates for coverage,
  dependency convergence, static analysis, licenses, SBOM vulnerabilities, 0.1.1 API
  compatibility, warning-free Javadocs, framework matrices, and consumer builds
- Standalone OTLP transport contract coverage for payloads, hierarchy, headers, endpoint safety,
  and redirect credential handling
- Independent Spring AI and LangChain4j consumer smokes for application-owned and standalone
  OpenTelemetry pipelines
- Langfuse v4 observation semantics, trace-local attribute propagation, and an exact-commit
  root/child/generation canary for API read-back

### Changed

- Automatic instrumentation no longer captures model input or output by default
- Exception message and stack capture, HTTP Principal export, and session ID export are opt-in
- Spring AI streaming state and bounded output buffers are created per subscription
- Non-proxyable model beans remain unchanged and explicit model-method annotations take precedence
  over automatic instrumentation
- The Boot 3 line now uses Spring Boot 3.5.16, Spring AI 1.0.9, OpenTelemetry 1.62.0, and Netty
  4.1.136.Final; CI also covers Spring AI 1.1.8 and LangChain4j 1.18.0
- `0.2.x` remains the Boot 3/Spring AI 1 line; Boot 4/Spring AI 2 moves to `0.3.x`
- The standalone exporter now uses the JDK HTTP sender, avoiding OkHttp and Kotlin classpath
  conflicts with the optional `langfuse-java` prompt client
- Maven Central publication stops at `VALIDATED` for manual approval before the GitHub release is
  published
- Root input/output use v4 observation attributes and remain dual-written to legacy trace
  attributes; raw model spans declare their v4 observation type

### Fixed

- Streaming completion, error, cancellation, and re-subscription no longer leak or reuse spans
- Oversized raw streaming output and stack-only exception capture no longer expose unsafe prefixes
  or throwable messages
- Spring AI scheduler/source boundaries and LangChain4j callbacks/listeners restore the correct
  observation and request metadata without retaining a cross-thread scope
- Provider spans inherit the wrapper observation, and scope restoration remains correct when a raw
  span ends first
- Application-owned OpenTelemetry SDKs are no longer duplicated, flushed, or shut down by the
  library
- Provider embedding/image methods and proxyable concrete or extension types retain their behavior;
  streaming-only LangChain4j beans are not exposed as synchronous models
- Annotated future and Reactor methods end at the real terminal event without duplicate model spans
- Spring AI document and bulk embedding adapters reject invalid `null` delegate results and record
  the tracing error
- Non-web Spring Boot applications start without optional servlet or WebFlux classes
- Consumer artifact installation no longer runs a zero-test JaCoCo coverage check
- `langfuse.enabled=false` now disables model instrumentation and operational signals even when an
  application supplies its own `LangfuseOtel` bean
- Trace name, user/session IDs, tags, metadata, version, release, and environment propagate to
  subsequent library and owned-pipeline descendants without cross-thread ThreadLocal leakage

## [0.1.1] - 2026-05-12

### Added

- `langfuse-otel-core`: `LangfuseContextSpanProcessor` — auto-propagates userId, sessionId, tags, environment to all child spans
- `langfuse-otel-core`: Javadoc for all public API classes
- `langfuse-otel-spring-boot-starter`: `LangfuseReactiveContextFilter` for WebFlux applications
- CI compatibility matrix: Spring AI 1.0.0 / 1.1.6 / 2.0.0-M6, LangChain4j 1.0.0 / 1.14.1

### Fixed

- `completion_start_time` format: epoch millis → ISO 8601 (Langfuse OTLP spec)
- LangChain4j streaming: `StringBuilder` → `StringBuffer` for thread safety
- `LangfuseReactiveContextFilter`: session ID race condition (`subscribe()` → `Mono.zip()`)

### Changed

- Surefire `excludedGroups` extracted to Maven property for CLI override

## [0.1.0] - 2026-05-08

### Added

- `langfuse-otel-core`: Builder pattern OTel SDK wrapper (`LangfuseOtel`)
- `langfuse-otel-core`: `LangfuseTrace`, `LangfuseGeneration`, `LangfuseSpan` with callback, try-with-resources, and manual `end()` APIs
- `langfuse-otel-core`: `LangfuseContext` ThreadLocal propagation for userId, sessionId, tags, environment
- `langfuse-otel-core`: Automatic error capture with OTel status and exception recording
- `langfuse-otel-core`: `SpanGuard` Cleaner-based span leak detection
- `langfuse-otel-core`: Graceful degradation — no-op mode when API keys are absent
- `langfuse-otel-core`: Prompt management integration via `langfuse-java` SDK (optional)
- `langfuse-otel-spring-boot-starter`: Auto-configuration with `application.yml` properties
- `langfuse-otel-spring-boot-starter`: Spring AI `ChatModel` automatic bean instrumentation
- `langfuse-otel-spring-boot-starter`: Spring AI streaming `ChatModel.stream()` auto-instrumentation
- `langfuse-otel-spring-boot-starter`: Spring AI `EmbeddingModel` automatic bean instrumentation
- `langfuse-otel-spring-boot-starter`: Spring AI `ImageModel` automatic bean instrumentation
- `langfuse-otel-spring-boot-starter`: LangChain4j `ChatModel` automatic bean instrumentation
- `langfuse-otel-spring-boot-starter`: LangChain4j `StreamingChatModel` auto-instrumentation
- `langfuse-otel-spring-boot-starter`: LangChain4j `EmbeddingModel` automatic bean instrumentation
- `langfuse-otel-spring-boot-starter`: LangChain4j `ImageModel` automatic bean instrumentation
- `langfuse-otel-spring-boot-starter`: `@ObserveGeneration` annotation
- `langfuse-otel-spring-boot-starter`: `LangfuseContextFilter` for HTTP request context propagation
- `langfuse-otel-spring-boot-starter`: `completion_start_time` attribute for streaming TTFT measurement
- Examples for Spring AI and LangChain4j
