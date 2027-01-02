<img align="right" src="docs/images/trace-mark.png" alt="" width="72" height="72">

# langfuse-otel-java

**Trace AI calls in Langfuse alongside your existing APM.** On Spring Boot 3 and 4,
send selected AI spans and their parent chain to Langfuse with the same trace IDs.
Your APM keeps its original spans. Plain Java applications can use Core independently.

[![CI](https://github.com/ChoMinGi/langfuse-otel-java/actions/workflows/ci.yml/badge.svg)](https://github.com/ChoMinGi/langfuse-otel-java/actions/workflows/ci.yml)
[![Java Core 11%2B / Starter 17%2B](https://img.shields.io/badge/Java-core%2011%2B%20%7C%20starter%2017%2B-blue)](https://openjdk.org/)
[![Maven Central](https://img.shields.io/maven-central/v/io.github.chomingi/langfuse-otel-core)](https://central.sonatype.com/artifact/io.github.chomingi/langfuse-otel-core)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)

[Documentation](https://chomingi.github.io/langfuse-otel-java/) &nbsp; [Quick start](#quick-start) &nbsp; [Spring Boot guide](docs/spring-boot.md) &nbsp; [Java API](docs/OBSERVATION-API.md) &nbsp; [Discussions](https://github.com/ChoMinGi/langfuse-otel-java/discussions) &nbsp; [Contribute](#contributing) &nbsp; [한국어](README.ko.md)

| If you use | Start with |
| --- | --- |
| Spring Boot 3 or 4 with an existing APM | [Filtered export](#spring-boot-with-an-existing-apm) for Spring AI and LangChain4j |
| Spring Boot with a dedicated Langfuse SDK | [Standalone mode](#spring-boot-dedicated-exporter-quick-start) |
| A provider SDK or your own async code | [Java Core](#standalone-no-spring) for explicit tool and model observations |
| A Collector already forwarding to Langfuse | [External mode](#existing-opentelemetry-sdk) to avoid double delivery |

**Upgrading from 0.2.x?** Review the [migration guide](docs/MIGRATION-0.3.md),
especially the Boot 3 host dependencies and WebFlux request ID changes.

**Boot 3 security updates.** Version 0.3.1 keeps your application's Spring versions.
Use your own patched Spring Boot parent or BOM and [check the application's resolved dependencies](consumer-tests/host-security/README.md).

The observation API and automatic instrumentation leave input and output capture off by default.

## Quick start

### Your first trace (Java 11+, no model API key)

The [first-trace](examples/first-trace/) and [cross-thread-trace](examples/cross-thread-trace/)
examples pin Core **0.3.0** from Maven Central. The application setup below targets **0.3.1**.
The first example sends a fixed question and answer and checks that Langfuse received the trace.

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

### Spring Boot with an existing APM

Keep your application's Spring Boot starter, dependency management and AI provider.
Choose **one** Langfuse starter for your Boot version. Both require Java 17 or later.

**Boot 3** with Spring AI 1 or LangChain4j

```xml
<dependency>
    <groupId>io.github.chomingi</groupId>
    <artifactId>langfuse-otel-spring-boot-starter</artifactId>
    <version>0.3.1</version>
</dependency>
```

**Boot 4** with Spring AI 2 or LangChain4j

```xml
<dependency>
    <groupId>io.github.chomingi</groupId>
    <artifactId>langfuse-otel-spring-boot4-starter</artifactId>
    <version>0.3.1</version>
</dependency>
```

For Gradle, select the matching dependency in `build.gradle.kts`.

```kotlin
repositories { mavenCentral() }

dependencies {
    implementation("io.github.chomingi:langfuse-otel-spring-boot-starter:0.3.1") // Boot 3
    // For Boot 4 replace the line above with
    // implementation("io.github.chomingi:langfuse-otel-spring-boot4-starter:0.3.1")
}
```

For `additional` mode, Boot 3 needs Actuator and `micrometer-tracing-bridge-otel`.
The Boot 4 starter includes both. For LangChain4j native chat, include the matching
`dev.langchain4j:langchain4j-observation` module. If your Collector already routes
to Langfuse, choose [external mode](#existing-opentelemetry-sdk).

```yaml
# application.yml
langfuse:
  otel-mode: additional
  host: ${LANGFUSE_HOST}
  public-key: ${LANGFUSE_PUBLIC_KEY}
  secret-key: ${LANGFUSE_SECRET_KEY}
```

Boot's OpenTelemetry SDK controls sampling. The extra exporter forwards recognized
AI operations, available token counts and minimal local parents. It omits prompts,
responses, raw span names and arbitrary application attributes. Allow individual
model names with `langfuse.allowed-models`. See the [filtering rules and limits](docs/spring-boot.md#boot-3-and-4-in-030).

### Spring Boot (Dedicated Exporter Quick Start)

Use the matching starter above with `standalone` to give Langfuse its own SDK and sampling.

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

Boot 3 uses supported Spring model proxies by default. Boot 4 maps native chat and
embedding observations into the dedicated SDK. Review the
[Boot 3 host patch requirements](SECURITY.md#boot-3-host-dependencies-in-030-rc1)
and [capture policies](docs/spring-boot.md#input-output-and-exceptions) before sending traffic.

### Standalone (No Spring)

```xml
<dependency>
    <groupId>io.github.chomingi</groupId>
    <artifactId>langfuse-otel-core</artifactId>
    <version>0.3.1</version>
</dependency>
```

For Gradle, add Core to `build.gradle.kts`.

```kotlin
// build.gradle.kts
dependencies {
    implementation("io.github.chomingi:langfuse-otel-core:0.3.1")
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
Your SDK or Collector handles export to Langfuse, flushing and shutdown.
The [SDK setup guide](docs/spring-boot.md#choose-the-opentelemetry-sdk) covers bean selection,
the OTLP endpoint, and authentication headers.

### Native Spring AI Observation (opt-in)

On **Boot 3**, if Spring AI already emits Micrometer observations through your OpenTelemetry SDK, set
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

**Tool calling on Boot 3.** In Spring AI 1.0.9 and 1.1.8, the internal tool loop can
report cumulative usage on later observations. Summing those observations can overcount
tokens. When using the native adapter in `external` mode, you can enable
[per-call OpenAI usage validation](docs/spring-boot.md#per-call-openai-usage)
to record verified provider counts. Boot 4 and `additional` retain the reported totals.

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
Bearer instead (available in 0.2.4 and later), pass `.projectId(projectId).secretKey(secretKey)` or set
`langfuse.project-id` and `langfuse.secret-key`; omit the public key. External mode
continues to use the application's exporter settings.

## What gets traced

Boot 4 uses native observations. See the [Boot 3 and 4 guide](docs/spring-boot.md#boot-3-and-4-in-030)
for export modes and coverage. The **Boot 3 decorators** support the following model calls
through Spring-managed proxies.

| Framework | Model calls |
| --- | --- |
| Spring AI | Chat, streaming chat, embeddings, and images |
| LangChain4j | Chat, streaming chat, embeddings, and image generation/editing |

It records model names, available token usage, and model parameters. Streaming first-token timing is provided by the decorator; native-mode parity is not verified.
Errors include the exception type by default. Input, output, exception messages, and stack traces
require opt-in. See the [method list and proxy limits](docs/spring-boot.md#what-gets-traced).

## Features

The Boot 3 starter offers additional instrumentation options.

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
| Java | 11, 17, 21 for Core and 17, 21 for both starters |
| OpenTelemetry SDK | Core baseline 1.69.0, Boot 4 starter baseline 1.68.0 |
| Spring Boot 3.5.16 | Spring AI 1.0.9 and 1.1.8, LangChain4j 1.0.0 and 1.18.0 |
| Spring Boot 4.2.1 | Spring AI 2.1.1 |
| LangChain4j native observations | 1.25.0-beta35 on Boot 3 and 4 |
| langfuse-java | 0.2.0, optional prompt client |
| Langfuse Cloud | OTLP v4 ingestion and Observations API v2 |
| Langfuse self-hosted | OTLP requires v3.22.0+; API v2 read-back requires v4. CI tests Core on 4.41.0 and the framework on 4.97.0. |

Framework consumer tests exercise chat calls in non-web Boot applications. Adapter tests also cover
streaming, embeddings, and images. See the [packaged consumer matrix](consumer-tests/dual-spring/README.md)
and [test coverage](docs/spring-boot.md#test-coverage).

## Production-preview limitations

- `additional` follows the host's sampling policy. Queue limits, late parents and transport
  failures can leave gaps. It does not guarantee delivery or replay failed batches.
- Boot 3 decorator tracing requires a call through a supported Spring proxy. Direct provider calls and
  non-proxyable model types need explicit instrumentation.
- In Boot 3 decorator mode, 0.3.1 keeps the request parent when a terminal
  signal triggers a resubscription to the same Spring AI `ChatModel` stream.
  For a fresh `ChatClient` request, [pass the parent explicitly](docs/spring-boot.md#resubscribing-to-spring-ai-streams).
- Provider-owned executors may need explicit context propagation. Configure application timeouts:
  observations remain open until completion, failure, or cancellation.
- Instrumented Reactor subscriptions use a process-global scheduler hook while active.
- Spring AOT and GraalVM native-image builds are not tested or supported.

See the [adapter limits](docs/spring-boot.md#limitations) and [data collection policy](SECURITY.md).
For support windows see the [maintenance policy](SECURITY.md#supported-versions).

## More documentation

- [Examples](examples/): first trace, Spring AI, and LangChain4j applications.
- [Migration to 0.3.0](docs/MIGRATION-0.3.md) and [migration from 0.1.x](docs/MIGRATION-0.2.md).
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
