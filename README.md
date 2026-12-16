<img align="right" src="docs/images/trace-mark.png" alt="" width="72" height="72">

# langfuse-otel-java

**Trace Java AI applications in Langfuse with OpenTelemetry.** Follow tool and model calls in one
trace and see token counts when the provider reports them.

[![CI](https://github.com/ChoMinGi/langfuse-otel-java/actions/workflows/ci.yml/badge.svg)](https://github.com/ChoMinGi/langfuse-otel-java/actions/workflows/ci.yml)
[![Java Core 11%2B / Starter 17%2B](https://img.shields.io/badge/Java-core%2011%2B%20%7C%20starter%2017%2B-blue)](https://openjdk.org/)
[![Maven Central](https://img.shields.io/maven-central/v/io.github.chomingi/langfuse-otel-core)](https://central.sonatype.com/artifact/io.github.chomingi/langfuse-otel-core)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)

[Documentation](https://chomingi.github.io/langfuse-otel-java/) &nbsp; [Quick start](#quick-start) &nbsp; [Spring Boot guide](docs/spring-boot.md) &nbsp; [Java API](docs/OBSERVATION-API.md) &nbsp; [Discussions](https://github.com/ChoMinGi/langfuse-otel-java/discussions) &nbsp; [Contribute](#contributing) &nbsp; [한국어](README.ko.md)

| If you use | Start with |
| --- | --- |
| Spring AI or LangChain4j in Spring Boot | [Spring Boot starter](#spring-boot-dedicated-exporter-quick-start) for automatic tracing of supported model beans |
| A provider SDK or your own async code | [Java core](#standalone-no-spring) for explicit tool and model observations |
| An existing OpenTelemetry SDK | [External mode](#existing-opentelemetry-sdk) with your own exporter |

[**0.2.3**](https://github.com/ChoMinGi/langfuse-otel-java/releases/tag/v0.2.3) is a production preview. The starter targets
Spring Boot 3 and supports Spring AI 1 and LangChain4j. Check [compatibility](#compatibility) before installing.
The observation API and automatic instrumentation leave input and output capture off by default.

This branch also contains the **unreleased `0.2.4-SNAPSHOT`**: an opt-in Spring AI native adapter,
Tool Calling and RAG tracing, and richer model telemetry. The Maven examples below still use the
published `0.2.3`; see [Unreleased in the changelog](CHANGELOG.md#unreleased) for the differences.

## Quick start

### Your first trace (Java 11+, no model API key)

The example sends a fixed question and answer to your Langfuse project. It downloads the
published core from Maven Central and checks that Langfuse received the trace.

Get your project keys from **Settings → API Keys** in Langfuse. Use the host for your project’s region.

```bash
git clone https://github.com/ChoMinGi/langfuse-otel-java.git
cd langfuse-otel-java

export LANGFUSE_HOST="https://cloud.langfuse.com" # EU; use your project's region
export LANGFUSE_PUBLIC_KEY="pk-lf-..."
export LANGFUSE_SECRET_KEY="sk-lf-..."

./mvnw -B -ntp -f examples/first-trace/pom.xml compile exec:java
```

For US projects, use `https://us.cloud.langfuse.com`; for Japan, `https://jp.cloud.langfuse.com`.
Self-hosted projects need HTTPS and Observations API v2. See the
[example guide](examples/first-trace/) for Windows commands and troubleshooting.

The command checks that Langfuse received all three observations, then prints a link:

```text
Verified 3 observations: CHAIN -> TOOL + GENERATION
Verified parent links, synthetic input/output, and shared metadata.
Open: https://<your-host>/project/<your-project>/traces/<trace-id>
```

![The java-first-trace parent in Langfuse with lookup-docs and answer-question as children](docs/images/first-trace.png)

*The example running against Langfuse 4.41.0.
[Screenshot and recorded observations](docs/images/README.md).*

[FirstTrace.java](examples/first-trace/src/main/java/com/example/FirstTrace.java) contains the
tracing code. It enables content capture for its fixed demo strings; choose a capture policy
before replacing them with application data.

Tried it? [Tell us what worked or where you got stuck](https://github.com/ChoMinGi/langfuse-otel-java/issues/new?template=first_trace_feedback.yml).
English and Korean are welcome.

## Add it to your application

### Spring Boot (Dedicated Exporter Quick Start)

Add the starter alongside your existing Spring AI or LangChain4j provider dependency:

```xml
<dependency>
    <groupId>io.github.chomingi</groupId>
    <artifactId>langfuse-otel-spring-boot-starter</artifactId>
    <version>0.2.3</version>
</dependency>
```

Or with Gradle (Kotlin DSL):

```kotlin
// build.gradle.kts
repositories { mavenCentral() }

dependencies {
    implementation("io.github.chomingi:langfuse-otel-spring-boot-starter:0.2.3")
}
```

```yaml
# application.yml
langfuse:
  otel-mode: standalone
  public-key: ${LANGFUSE_PUBLIC_KEY}
  secret-key: ${LANGFUSE_SECRET_KEY}
  host: https://cloud.langfuse.com
```

![With the Spring Boot starter configured, the same Spring AI chatModel.call invocation exports a chat span for smoke-model.](docs/images/spring-ai-tracing.gif)

*Illustration based on the [Spring AI consumer test](consumer-tests/spring-boot-consumer/src/test/java/com/example/consumer/SpringBootConsumerStandaloneSmokeTest.java).
The test uses a stub model and checks the exported span locally.*

Calls through supported Spring-managed model proxies now produce observations with model details
and usage when available. To include prompts and responses, enable
[content capture](docs/spring-boot.md#input-output-and-exceptions).

This configuration creates a dedicated SDK and exporter. If your application already owns an
OpenTelemetry SDK, use [external mode](docs/spring-boot.md#choose-the-opentelemetry-sdk).
The starter leaves provider and web server dependencies to your application. Boot 3 web apps
also need to review the [Spring 6.2 limitations](SECURITY.md#spring-62-web-framework-limitations).

### Standalone (No Spring)

```xml
<dependency>
    <groupId>io.github.chomingi</groupId>
    <artifactId>langfuse-otel-core</artifactId>
    <version>0.2.3</version>
</dependency>
```

Or with Gradle (Kotlin DSL):

```kotlin
// build.gradle.kts
dependencies {
    implementation("io.github.chomingi:langfuse-otel-core:0.2.3")
}
```

Create a `LangfuseOtel` instance for the application's lifetime, as shown in the
[first-trace example](examples/first-trace/). Wrap a call with an observation:

```java
try (var observation = langfuse.observation("chat", ObservationType.GENERATION).start();
     var scope = observation.makeCurrent()) {
    try {
        observation.input(prompt);
        var response = model.call(prompt);
        observation.output(response);
    } catch (RuntimeException | Error failure) {
        observation.fail(failure);
        throw failure;
    }
}
```

Here, `model` and `prompt` are application code. `input()` and `output()` use the capture policy
and collect nothing by default. Closing the scope restores the thread's context; closing the
observation ends its span. Call `fail()` to record an error.

For async calls, explicit parents, and cancellation, see the [observation API](docs/OBSERVATION-API.md).
Use one instrumentation path per model call to avoid recording both a manual and an automatic
generation.

<a id="existing-opentelemetry-sdk-production-recommended"></a>

### Existing OpenTelemetry SDK

Use `LangfuseOtel.externalBuilder(openTelemetry)` in plain Java. In Spring, set
`langfuse.otel-mode=external` and supply an `OpenTelemetry` bean.
Your SDK or Collector must export to Langfuse; the library leaves its flush and shutdown to you.
The [SDK setup guide](docs/spring-boot.md#choose-the-opentelemetry-sdk) covers bean selection,
the OTLP endpoint, and authentication headers.

### Native Spring AI Observation (opt-in, unreleased)

If Spring AI already emits Micrometer observations through your OpenTelemetry SDK, set
`langfuse.otel-mode=external` and `langfuse.spring-ai.instrumentation=native`. Keep the Boot
observation registry and Micrometer OTel bridge enabled. Decorator mode remains the default.

The Langfuse 4.97.0 Docker comparison uses one synthetic model call (5 input and 3 output tokens):

| Configuration | Generations | Input / output tokens |
|---|---:|---:|
| Official Spring AI integration only | 1 | 5 / 3 |
| Default starter alongside native Spring AI tracing | 2 | 10 / 6 |
| Native adapter | 1 | 5 / 3 |

Official tracing already gets the count right. The adapter's added value is to apply the
starter's Langfuse metadata and opt-in redaction and capture policies to that single span.
See the [reproducible trace comparison](docs/native-observation-p0-verification.md) and
[configuration and logging boundaries](docs/spring-boot.md#opt-in-to-native-spring-ai-observation-tracing).

**Tool calling limitation:** With Spring AI 1.0.9 or 1.1.8's internal tool execution loop,
Spring AI can report cumulative usage on a later model observation. The native adapter
avoids duplicate spans but does not correct those usage values. Summing them across
model observations can overcount tokens ([synthetic reproduction: 34 reported vs. 26 actual](https://github.com/ChoMinGi/langfuse-otel-java/blob/71104b6f6b641d30fa77645faf9bff3f441693a6/docs/native-tool-usage-upstream-repro.md)).

For application-managed Spring AI tool loops, the [native tool workflow guide](docs/native-tool-observability.md)
shows how to correlate provider tool IDs without changing the trace hierarchy. Disable Spring AI's internal tool
execution for this recipe so each model round reports its own usage rather than cumulative usage.

For Spring AI RAG, the native adapter reuses the existing query observation as a Langfuse
`RETRIEVER` rather than creating another search span. The [RAG verification guide](docs/native-rag-observability.md)
covers the capture defaults, empty results, failures, and a workflow that combines RAG and tools.

The [rich model telemetry guide](docs/rich-model-telemetry.md) explains separate request and response
models, tested usage breakdowns, and the opt-in native structured message format. Input and output
capture remain off by default.

For the **standalone** exporter, Basic is still the default (public + secret key). To use
Bearer instead (unreleased; not available in 0.2.3), pass `.projectId(projectId).secretKey(secretKey)` or set
`langfuse.project-id` and `langfuse.secret-key`; omit the public key. External mode
continues to use the application's exporter settings.

## What gets traced

The starter supports these model calls through Spring-managed proxies:

| Framework | Model calls |
| --- | --- |
| Spring AI | Chat, streaming chat, embeddings, and images |
| LangChain4j | Chat, streaming chat, embeddings, and image generation/editing |

It records model names, available token usage, and model parameters. Streaming first-token timing is provided by the decorator; native-mode parity is not verified.
Errors include the exception type by default. Input, output, exception messages, and stack traces
require opt-in. See the [method list and proxy limits](docs/spring-boot.md#what-gets-traced).

## Features

- Add `@ObserveGeneration` to a Spring service method to record a generation.
- Attach user/session IDs, tags, and request metadata to child observations.
- Apply content and exception redactors before export.
- Read local exporter status, or use the optional Actuator health component and meters.
- Link prompts from the optional `langfuse-java` client to legacy generation spans.

The [Spring Boot guide](docs/spring-boot.md) covers annotations, context, redaction, and health.
The [observation guide](docs/OBSERVATION-API.md#prompt-versioning-with-the-legacy-api) includes prompt linking.

## Compatibility

| Dependency | Tested version / requirement |
| --- | --- |
| Java | Core: 11, 17, 21; starter: 17, 21 |
| OpenTelemetry SDK | 1.66.0 |
| Spring Boot | 3.5.16 |
| Spring AI | 1.0.9 / 1.1.8 |
| LangChain4j | 1.0.0 / 1.18.0 |
| langfuse-java | 0.2.0, optional prompt client |
| Langfuse Cloud | OTLP v4 ingestion and Observations API v2 |
| Langfuse self-hosted | OTLP requires v3.22.0+; API v2 read-back requires v4. Snapshot CI tests Core on 4.41.0 and the framework on 4.97.0. |

Framework consumer tests exercise chat calls in non-web Boot applications. Adapter tests also cover
streaming, embeddings, and images. See [test coverage](docs/spring-boot.md#test-coverage) for the
scope and [release verification](docs/verification/RELEASE-0.2.3.md) for the published artifacts.

## Production-preview limitations

- Automatic tracing requires a call through a supported Spring proxy. Direct provider calls and
  non-proxyable model types need explicit instrumentation.
- Provider-owned executors may need explicit context propagation. Configure application timeouts:
  observations remain open until completion, failure, or cancellation.
- Instrumented Reactor subscriptions use a process-global scheduler hook while active.
- Spring AOT and GraalVM native-image builds are not tested or supported.

See the [adapter limits](docs/spring-boot.md#limitations) and [data collection policy](SECURITY.md).
Boot 4 and Spring AI 2 are planned for a later starter line; see the [roadmap](ROADMAP.md) and
[maintenance policy](SECURITY.md#supported-versions).

## More documentation

- [Examples](examples/): first trace, Spring AI, and LangChain4j applications.
- [Migration from 0.1.x](docs/MIGRATION-0.2.md).
- [Design](docs/DESIGN.md): lifecycle, context propagation, and SDK ownership.
- [Changelog](CHANGELOG.md) and [release notes](https://github.com/ChoMinGi/langfuse-otel-java/releases).

## Contributing

What are you trying to trace? [Ask a question](https://github.com/ChoMinGi/langfuse-otel-java/discussions/categories/q-a)
or [share an idea](https://github.com/ChoMinGi/langfuse-otel-java/discussions/categories/ideas) in English or Korean.
A few words about what you expected or where you got stuck are enough.
Please leave out keys, private prompts, and customer data.

For a first PR, pick a [good first issue](https://github.com/ChoMinGi/langfuse-otel-java/issues?q=is%3Aissue%20is%3Aopen%20label%3A%22good%20first%20issue%22)
or browse [requests for help](https://github.com/ChoMinGi/langfuse-otel-java/issues?q=is%3Aissue%20is%3Aopen%20label%3A%22help%20wanted%22).
The [roadmap](ROADMAP.md) lists work on `main`, what is next, and ways to help.
Read the [contributing guide](CONTRIBUTING.md) and [code of conduct](CODE_OF_CONDUCT.md).
Please open an issue before starting a new feature.

## License

[MIT](LICENSE).
