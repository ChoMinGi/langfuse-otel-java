# Spring Boot guide

The starter traces supported Spring AI and LangChain4j model beans. Start with the
[dependency and configuration](../README.md#spring-boot-with-an-existing-apm),
then use this guide to choose an exporter, control captured data, or add request metadata.

Keep your framework, provider, and web server dependencies in the application. The starter
does not select a model provider or install an MVC/WebFlux server.

## Boot 3 and 4 in 0.3.0

On Java 17 or later, add one starter from `io.github.chomingi` at version
`0.3.1` to the application. Keep the application's Boot BOM and model provider dependencies.
The Boot 3 version below is a compatibility test baseline. For deployment, use a
patched platform and [check the application](../consumer-tests/host-security/README.md).

| Target | Artifact | Default behavior |
| --- | --- | --- |
| Java 11+ | `langfuse-otel-core` | Independent SDK with no Spring dependency. The external builder accepts an application SDK. |
| Boot 3.5.16, Java 17+ | `langfuse-otel-spring-boot-starter` | Existing `auto`, `standalone` and `external` behavior. Opt in to `additional` for native export. |
| Boot 4.2.1, Java 17+ | `langfuse-otel-spring-boot4-starter` | Native observations. `auto` uses `additional` with complete credentials and `external` otherwise. Includes Actuator and the Micrometer OTel bridge. |

For Boot 3, keep your existing web, batch or base Boot starter. If the Langfuse
dependency was the only source of Spring Boot in your application, declare
`org.springframework.boot:spring-boot-starter` directly under your own Boot parent
or BOM. The starter includes AspectJ for `@ObserveGeneration`. The [Boot 3 security
notes](../SECURITY.md#boot-3-host-dependencies-in-030-rc1) cover host patch levels.

For Boot 3 additional mode, enable Actuator and the Micrometer OTel tracing bridge in
the application. For LangChain4j native chat on either version, include
`dev.langchain4j:langchain4j-observation` matching the provider. The starter registers
the official observation listener if missing. A manually created model must attach
its listeners. The [packaged tests](../consumer-tests/dual-spring/README.md) include
the case where both provider starters claim the same bean name.

```yaml
langfuse:
  otel-mode: additional
  host: ${LANGFUSE_HOST}
  public-key: ${LANGFUSE_PUBLIC_KEY}
  secret-key: ${LANGFUSE_SECRET_KEY}
  allowed-models: gpt-4o-mini
  follow-late-parents: true
```

For Bearer authentication replace `public-key` with `project-id`. Explicit
`additional` requires credentials and Boot's managed `otelSdkTracerProvider`.
The host remains responsible for sampling, flushing and closing the pipeline. Use
`external` when the application's Collector already forwards traces to Langfuse.
The starter checks matching configured direct OTLP URLs. It cannot inspect routing
inside a Collector, a Java agent, or a custom exporter.

The extra processor reuses host trace and span IDs. Its queue holds 2,048 ended
spans and exports batches of up to 512. Filtering runs on the batch worker.
It copies recognized AI operations, numeric token counts and explicitly allowed
model names, plus minimal local ancestors. It drops arbitrary span names, prompt
and response text, status descriptions, resource tags, events, links and trace state.
Host export retains the original spans. These filtering rules apply only to the
additional destination. No prompt or response capture setting overrides them.

When a local parent ends after the AI batch, the exporter remembers its trace and
span IDs for up to 60 seconds, bounded to 4,096 pending IDs. Entries expire on the
next batch and are cleared at shutdown. Setting `follow-late-parents: false` limits
matching to the same batch. Earlier batches, remote parents, sampling, overflow
and transport failures can all leave gaps. No durable replay or exactly-once guarantee
is provided. Set `management.tracing.sampling.probability` deliberately, as any change
also affects the application's APM. For independent capture use `standalone`.

Boot 4 standalone maps native chat and embedding observations into the owned SDK.
The starter keeps model names only when explicitly allowed. The Boot 3 decorators,
annotations, request filters and opt-in per-call usage correction described below
remain Boot 3 features. Additional mode disables the Boot 3 model decorators and
uses provider observations as reported. It does not reconcile cumulative tool usage.

## Choose the OpenTelemetry SDK

The following sections describe the original Boot 3 starter. Set `langfuse.otel-mode` according to who owns trace export.

| Mode | Behavior |
| --- | --- |
| `auto` (default) | Reuse an application `OpenTelemetry` bean, or create a dedicated SDK if none exists. |
| `external` | Require an application `OpenTelemetry` bean. |
| `standalone` | Create and own a dedicated Langfuse SDK and exporter. |
| `additional` (0.3.0) | Attach a filtered side exporter to the Boot-managed tracing SDK. |

For `auto` and `external`, Spring must be able to select one bean: a single candidate or one marked
`@Primary`. Ambiguous candidates fail at startup. `external` also fails when no candidate exists.

In `external` mode or when `auto` selects an external SDK on Boot 3, your application owns export, flush, and shutdown. Configure that SDK or
its Collector to send traces to Langfuse. The starter warns if Langfuse keys are configured because
it does not use them in external mode.

For an OTLP/HTTP exporter configured through standard environment variables:

```bash
export AUTH_STRING="$(printf '%s' "${LANGFUSE_PUBLIC_KEY}:${LANGFUSE_SECRET_KEY}" | base64 | tr -d '\n')"
export OTEL_EXPORTER_OTLP_ENDPOINT="https://cloud.langfuse.com/api/public/otel"
export OTEL_EXPORTER_OTLP_PROTOCOL="http/protobuf"
export OTEL_EXPORTER_OTLP_HEADERS="Authorization=Basic ${AUTH_STRING},x-langfuse-ingestion-version=4"
```

Configure equivalent endpoint and headers when building the SDK or Collector directly. The
ingestion-version header enables real-time v4 ingestion; without it, directly ingested traces can
be delayed. See Langfuse's [OpenTelemetry guide](https://langfuse.com/integrations/native/opentelemetry)
for other regions, self-hosting, and signal-specific settings.

In plain Java, use `externalBuilder`:

```java
try (LangfuseOtel langfuse = LangfuseOtel.externalBuilder(openTelemetry).build()) {
    langfuse.trace("my-flow", trace -> { /* ... */ });
}
// openTelemetry remains owned by the application
```

Use `LangfuseOtel.builder()` when you want the library to own a dedicated SDK and exporter.

The library applies Langfuse context directly to spans it creates. It cannot add a processor to an
already-built external SDK. To copy the same metadata onto third-party spans, set the attributes
yourself or install a span processor when building your SDK.

### Standalone OTLP authentication

Basic uses `langfuse.public-key` and `langfuse.secret-key` as before. Bearer is supported starting with 0.2.4 and requires
`langfuse.project-id` and `langfuse.secret-key` instead. The two forms are mutually exclusive;
the exporter sends `langfuse-project-id` only with Bearer and never falls back between forms.
A wrong header is not proof of rejection. Langfuse 4.97.0 routes a project-bound key to
the key's own project even when this header disagrees. Use a key scoped to the intended project;
HTTP 200 does not confirm that the requested project ID was used.
Keep HTTPS enabled except for the pre-existing explicit loopback-only development option.
The external SDK remains responsible for its own authentication.

## Opt in to native Spring AI Observation tracing

This mode is available starting with starter version 0.2.4.

Use this mode when a Boot application already sends Spring AI Micrometer observations through its own
OpenTelemetry SDK. This is not an exporter. Keep Actuator observation auto-configuration, the
Micrometer OpenTelemetry bridge, and your existing OTLP pipeline enabled. Use the same application's
OpenTelemetry SDK for Micrometer and the starter. Do not manually register a second tracing handler
on the same registry. The existing Spring AI decorator remains the default; LangChain4j is unchanged.
Explicitly disabled tracing or GenAI observations, or an inactive observation registry, fail startup
with a configuration error in native mode. There is no silent fallback or second pipeline.

```yaml
langfuse:
  otel-mode: external
  spring-ai:
    instrumentation: native
```

Boot selects the Langfuse-aware tracing handler **instead of** its generic handler for Spring AI
model and tool observations. It uses the same Micrometer tracer and parent context,
preserves native sampling and scope, and uses Core to apply content and exception capture policies.
An application using other custom tracing handlers, auto-instrumentation agents, or manual
`@ObserveGeneration` spans must still decide which layer owns each operation.

To export to Langfuse, configure the application exporter for OTLP/HTTP, sending to
`/api/public/otel/v1/traces` with `x-langfuse-ingestion-version: 4`.
The [Langfuse OTLP guide](https://langfuse.com/integrations/native/opentelemetry) documents Basic
authentication with public/secret keys, and Bearer authentication with a secret key and
`langfuse-project-id`. Credentials are managed by the exporter, not this adapter.

Leave Spring AI's prompt, completion, tool content, and observation error logging off: native mode
rejects supported framework switches that bypass Langfuse capture. Configure `langfuse.content`,
`langfuse.exception` and the existing redactors instead. Cancellation does not capture a partial
model response. This applies to the adapter-owned spans, not arbitrary third-party telemetry or logs.
Spring AI 1.0.x's `MessageAggregator` can still log a streaming exception outside Observation;
if your log sink must not contain provider errors, filter that logger independently (for example,
`logging.level.org.springframework.ai.chat.model.MessageAggregator=OFF`).
Image and embedding binary/vector output are not recorded by the native adapter.

### Per-call OpenAI usage

Spring AI 1.0.9 and 1.1.8 can report the entire conversation's running total on
a later model call in the internal tool loop. A first response of 8 tokens and
a second of 18 then appear as 8 and 26. To record 8 and 18 on the two existing
spans while keeping the application's final response at 26, enable this option.

```yaml
langfuse:
  otel-mode: external
  spring-ai:
    instrumentation: native
    usage-validation: true
```

This option defaults to off. It requires the native setup above. The starter adds
a class proxy to a plain Spring-managed `OpenAiApi` bean, including the one supplied
by Spring AI OpenAI auto-configuration. If you construct the API outside Spring,
pass the same observation registry to the client wrapper and model.

```java
var client = SpringAiOpenAiObservability.instrument(api, registry);
var model = OpenAiChatModel.builder()
        .openAiApi(client)
        .observationRegistry(registry)
        .build();
```

The wrapper reads typed responses before Spring AI combines token counts.
It does not read HTTP bodies, add provider calls or trigger retries. State is
scoped to one native chat observation. The stream subscriber supplies the observation,
so concurrent subscriptions do not share a token counter. No raw content or response
ID is kept by the validator. Existing content and exception policies still apply.

| Span attribute | Interpretation |
|---|---|
| `spring_ai.langfuse.usage.validation` | `matched` if input, output and total agree, `mismatch` if comparable counts differ, otherwise `unverified` |
| `spring_ai.langfuse.usage.observed_total_tokens` | Original total supplied by Spring AI, when present |
| `spring_ai.langfuse.usage.provider_total_tokens` | Total from a single complete provider report |
| `spring_ai.langfuse.usage.reason` | Why the comparison was unavailable |
| `spring_ai.langfuse.provider.attempts` and `failed_attempts` | Client calls or subscriptions and failed attempts within this model observation |
| `spring_ai.langfuse.provider.active_at_model_stop` | Native stream stopped with no response or error while upstream cancellation was still pending |

Use only `gen_ai.usage.*` or `langfuse.observation.usage_details` for aggregation.
The diagnostic totals are for comparison. They must never be added to those counts.
A complete, nonnegative provider report whose input and output sum to its total
supplies both canonical fields, even if Spring AI omitted its own counts. The
Langfuse breakdown separates cached input and reasoning output where available.

If an intercepted call has no usable usage, conflicting reports, an error or a
cancellation, both canonical representations are omitted. No prior round is subtracted.
If there was no interception at all, such as an unwrapped client, custom subclass
or existing proxy, the original framework usage remains visible with
`unverified` and `no_provider_observation`. Check for this reason before relying on
a deployment. Exclude unverified calls from strict comparisons.

For streaming, request usage from the provider if supported. The wrapper records
completion start at the first non-empty text delta in the typed API stream, including
whitespace. It cannot see earlier transport events hidden by the client. An outer
Reactor retry starts a new observation. Counts refer to visible API attempts and
exclude lower-level HTTP retries and unreported charges. This option changes trace
attributes only. Application responses, Micrometer billing inputs and other exporters
that create independent spans keep their own behavior. Verify the setup with the
[local Boot comparison](../experiments/spring-usage-integrity/README.md).

## Local Docker

The Docker checks in this repository put a TLS proxy in front of Langfuse. Use that setup
or an HTTPS-capable collector for local testing.

`langfuse.allow-insecure-http-for-development=true` allows a plaintext endpoint on
`localhost` or a literal loopback address. It changes endpoint validation only; it does
not select the HTTP protocol used by the exporter. A previous direct-Docker failure is
recorded in [#9](https://github.com/ChoMinGi/langfuse-otel-java/issues/9). That issue is closed,
but the current read-back checks use TLS and do not verify direct plaintext Docker export.
Use disposable credentials for local testing.

## What gets traced

Calls must pass through a Spring-managed proxy implementing one of these model interfaces.
Objects created with `new`, direct provider-SDK calls, and calls that bypass the proxy are not
automatically traced.

### Spring AI

| Model | Methods | Operation |
|-------|---------|-----------|
| `ChatModel` | `call(Prompt)` | `chat` |
| `ChatModel` | `stream(Prompt)` | `chat` (with TTFT) |
| `EmbeddingModel` | `call(EmbeddingRequest)`, document and bulk `embed(...)` | `embeddings` |
| `ImageModel` | `call(ImagePrompt)` | `image_generation` |

Reactor scheduler transitions and downstream signals are bridged automatically. Provider adapters
that own a raw, plain-thread source can place
`ReactorContextPropagation.wrap(rawPublisher)` at that source boundary. See the
[async lifecycle design](DESIGN.md#asynchronous-observation-and-context-lifecycle) for the exact
boundary.

For Spring AI streams and reactive `@ObserveGeneration` methods, an explicit OpenTelemetry
`Context.class` in Reactor selects the parent request. Supply its Langfuse metadata with
`LangfuseContext.storeIn(parent, metadata)` or `LangfuseContext.reactorContextKey()`. If both
are absent, the request starts without metadata from the subscribing thread or assembly site.

Downstream cancellation records `langfuse.observation.status_message=cancelled` without an
error or partial output. This includes `take(1)`, a downstream `timeout`, and cancellation
after an SSE event. The marker describes the signal seen by the model, regardless of its
cause. A timeout emitted by the provider remains an error. Cancelled `@ObserveGeneration`
completion stages also receive the marker. If a Spring AI chunk cannot be read, tracing
omits the entire output while forwarding the responses and collecting available usage.

#### Resubscribing to Spring AI streams

In 0.3.1 the Boot 3 decorator keeps the request parent when completion, error
or early cancellation triggers a resubscription to the same `ChatModel.stream(prompt)`
publisher. The attempts have separate generation spans under the request. A
subscription made while an invocation is active can still be nested. In 0.3.0,
repeating after completion or cancellation can attach a generation to the prior attempt.

A new `ChatClient` request creates another publisher. Capture the request's
`io.opentelemetry.context.Context` while the request is current and pass it
explicitly when building the stream. This pattern also works on 0.3.0.

```java
Context requestParent = Context.current();
Flux<ChatResponse> responses = Flux.defer(() ->
        chatClient.prompt().user(question).stream().chatResponse())
    .contextWrite(ctx -> ctx.put(Context.class, requestParent));
```

For `ChatModel.stream(prompt)`, apply the same `contextWrite` to the model stream.
For `ChatClient`, create the request inside `Flux.defer`. Spring AI 1.0.9 and 1.1.8
can exhaust the advisor chain if a second subscription reuses the same response
publisher. A fresh request can call the provider again. Keep the application's retry
and cancellation policy in control and account for extra calls when measuring usage.

### LangChain4j

| Model | Methods | Operation |
|-------|---------|-----------|
| `ChatModel` | `chat(ChatRequest)` | `chat` |
| `StreamingChatModel` | `chat(ChatRequest, Handler)` | `chat` (with TTFT) |
| `EmbeddingModel` | `embedAll(...)`, `embed(...)` | `embeddings` |
| `ImageModel` | `generate(...)`, `edit(...)` | `image_generation` |

Streaming callbacks and model listeners restore the wrapper observation and immutable request
metadata. Provider adapters that control task submission can use
`LangChain4jStreamingContext.wrap(...)`, `taskWrapping(...)`, or a per-request `Snapshot`.
Opaque provider executors remain outside the generic SPI; the
[async lifecycle design](DESIGN.md#asynchronous-observation-and-context-lifecycle) describes that
limit.

### Auto-captured attributes

| Attribute | Description |
|-----------|-------------|
| Model name | Request & response model |
| Input | Disabled by default; messages, embedding text, or image prompt when opted in |
| Output | Disabled by default; response or accumulated stream when opted in |
| Token usage | Input, output, and total tokens |
| Temperature, top_p, max_tokens | Model parameters |
| TTFT | Elapsed time to the first non-empty text fragment in a decorated chat stream |
| Errors | Exception type by default; policy-processed message/stack trace only after explicit opt-in |

Streaming decorators record the completion start even when output capture is disabled.
Whitespace counts as text. Empty chunks, metadata and tool-only updates do not set the
timestamp. A stream that ends, fails or is cancelled before any text has no completion
start. This measures arrival at the decorator, not the provider's token generation time.
A terminal Spring AI native observation alone cannot reconstruct the individual chunks.

## @ObserveGeneration

Add the annotation to a Spring service method:

```java
@Service
public class LLMService {
    @ObserveGeneration(name = "summarize", model = "gpt-4o", system = "openai")
    public String summarize(String text) {
        return callLLM(text);
    }
}
```

The annotation supports synchronous methods, `CompletionStage`, and Reactor `Mono`/`Flux`.
It returns the original stage; Reactor creates one observation per subscription. On a model bean,
the annotation takes precedence over automatic instrumentation.

Call the method through its Spring proxy. Self-invocation and private methods are not advised.
CGLIB cannot advise final methods or final classes. Since 0.2.1, JDK proxies resolve
implementation-method annotations, including final implementations and generic bridge methods.
For that path, use `spring.aop.proxy-target-class=false` and inject the interface.
Ordering with other advice, such as `@Transactional`, is not guaranteed.

## Request context

```java
LangfuseTraceContext metadata = LangfuseTraceContext.builder()
        .userId("user-123")
        .sessionId("session-456")
        .tags("prod", "v2")
        .build();

try (Scope ignored = LangfuseContext.makeCurrent(metadata)) {
    langfuse.trace("flow", trace -> { /* ... */ });
}
```

The legacy `LangfuseContext.set*()` methods remain available for synchronous code.

Trace name, user/session IDs, tags, metadata, version, release, and environment are copied when a
library-created descendant starts. Set fluent trace-wide values before creating children when all
observations must agree; already-started spans are not backfilled. While a `LangfuseTrace` is
active, its trace-local carrier is authoritative, so nested `storeIn(...)` or `makeCurrent(...)`
metadata does not replace that trace. Use the trace fluent setters for intentional updates.

### Boot 3 request filters

Enable `langfuse.context.capture-user-id` and `langfuse.context.capture-session-id`
independently. Both default to `false`. The Servlet filter still reads the principal
name and existing HTTP session ID via `getUserPrincipal()` and `getSession(false)`.

**WebFlux applications that already enable either flag must migrate before upgrading.**
In an earlier application `WebFilter`, set the corresponding exchange attributes
using trusted, non-secret analytics IDs your server already has. For example, use
`@Order(Ordered.LOWEST_PRECEDENCE - 101)` to run before the Langfuse filter at
`@Order(Ordered.LOWEST_PRECEDENCE - 100)`.

```java
// In your application filter, set only the IDs available for this request.
if (userAnalyticsId != null) {
    exchange.getAttributes().put(LangfuseReactiveContextFilter.USER_ID_ATTRIBUTE, userAnalyticsId);
}
if (sessionAnalyticsId != null) {
    exchange.getAttributes().put(LangfuseReactiveContextFilter.SESSION_ID_ATTRIBUTE, sessionAnalyticsId);
}
return chain.filter(exchange);
```

Each flag allows only the matching nonblank `String` attribute. The filter omits
missing or invalid IDs. It never calls `getPrincipal()` or `getSession()` and has
no header or cookie fallback. Do not resolve a session just for telemetry.

## Input, output, and exceptions

Input and output capture are off by default. Enable either direction and set a length limit:

```yaml
langfuse:
  content:
    capture-input: true
    capture-output: true
    max-length: 8192
```

To redact content before export, provide one thread-safe bean:

```java
@Bean
ContentRedactor contentRedactor() {
    return (type, content) -> content.replaceAll("(?i)api[-_ ]?key\\s*[:=]\\s*\\S+", "[REDACTED]");
}
```

This regex is an example; it does not cover every form of sensitive data. Supply one thread-safe
redactor for the data your application handles. Without a redactor bean, enabled content is sent
unchanged up to the length limit. Multiple beans, a redactor failure, or a null result drop the
affected content.

Only the exception type is recorded by default. Message and stack capture have separate settings:

```yaml
langfuse:
  exception:
    capture-message: false
    capture-stack-trace: false
    max-length: 8192
```

Exception detail capture follows the same rule with `ExceptionRedactor`. See
[SECURITY.md](../SECURITY.md) for the full data boundary and fail-closed behavior.

## Health and metrics

If keys are missing or standalone setup fails, the default fail-safe mode keeps the application
running without sending traces. Check `LangfuseOtel.getStatus()` for fallback, ownership, export,
queue-drop, flush and shutdown state. Reading status makes no network request.

For a library-owned SDK, `close()` requests shutdown once and waits up to ten seconds
for its result. `getStatus().getShutdownState()` starts at `NOT_REQUESTED`, changes to
`IN_PROGRESS`, then retains `SUCCEEDED`, `FAILED` or `TIMED_OUT`. A later completion
does not replace a timeout. External and no-op instances report `NOT_MANAGED`.
The last explicit flush result stays separate. Neither result confirms storage in Langfuse.

Add `spring-boot-starter-actuator` to expose a `langfuse` health component and Micrometer meters:

- `UP`: the standalone pipeline is owned and has no current failure. This can include the initial state before the first export.
- `DOWN`: the latest export failed, a queue drop has not yet been followed by a successful export, or the latest flush failed or timed out.
- `OUT_OF_SERVICE`: fail-safe construction produced the library's no-op fallback.
- `UNKNOWN`: OpenTelemetry is application-owned, so its exporter, queue, and flush state are not observed here.

Owned pipelines publish fallback, export-failure, queue-drop, and flush meters. External mode omits
transport meters because this library does not own that pipeline. A successful flush confirms a
local SDK drain, not remote ingestion.

Keep this component out of liveness. Include it in readiness only if trace-delivery failure should
stop the application from receiving traffic.

## Configuration

| Property | Default | Description |
|----------|---------|-------------|
| `langfuse.public-key` | — | Standalone mode public key; not used with an external OTel bean |
| `langfuse.secret-key` | — | Standalone mode secret key; not used with an external OTel bean |
| `langfuse.host` | `https://cloud.langfuse.com` | Standalone mode Langfuse host URL |
| `langfuse.allow-insecure-http-for-development` | `false` | Allow a plaintext standalone HTTP endpoint on `localhost` or a literal loopback address only |
| `langfuse.service-name` | `langfuse-app` | Standalone mode service name |
| `langfuse.environment` | — | Standalone resource environment (e.g., `production`) |
| `langfuse.release` | — | Standalone resource release version |
| `langfuse.enabled` | `true` | Enable/disable starter auto-configuration |
| `langfuse.otel-mode` | `auto` | `auto`, `external`, `standalone`, or `additional` (0.3.0) |
| `langfuse.spring-ai.usage-validation` | `false` | Compare OpenAI chat usage per native model observation |
| `langfuse.content.capture-input` | `false` | Capture automatic model input |
| `langfuse.content.capture-output` | `false` | Capture automatic model output |
| `langfuse.content.max-length` | `8192` | Maximum UTF-16 units retained after redaction |
| `langfuse.exception.capture-message` | `false` | Capture policy-processed exception messages from automatic instrumentation |
| `langfuse.exception.capture-stack-trace` | `false` | Capture policy-processed exception stack traces from automatic instrumentation |
| `langfuse.exception.max-length` | `8192` | Maximum UTF-16 units retained per exception detail after redaction |
| `langfuse.context.capture-user-id` | `false` | Export the Servlet principal name or [WebFlux user attribute](#boot-3-request-filters) as `user.id` |
| `langfuse.context.capture-session-id` | `false` | Export the existing Servlet session ID or [WebFlux session attribute](#boot-3-request-filters) as `session.id`. Never export bearer credentials. |

## Limitations

- Generic instrumentation cannot enter opaque provider-owned executors. Integrations that own a
  raw source or scheduling boundary must use the supplied context adapters.
- During active instrumented Reactor subscriptions, a keyed `Schedulers.onScheduleHook` is
  process-global. Every Reactor scheduled task in the JVM performs a small decorator lookup during
  that window; unrelated tasks receive no Langfuse context, and the hook is removed after the last
  lease ends.
- Async observations are terminal-driven and have no library timeout. A publisher, stage, or
  LangChain4j provider that never completes, errors, or is cancelled can leave its observation
  open; configure provider/application timeouts and cancellation.
- Final or otherwise non-proxyable model types are left unchanged and logged as uninstrumented.
  Annotation-based tracing also cannot advise self-invocation, private methods, or final methods
  through class-based proxies. Existing JDK proxies can advise public interface methods.
- `0.2.x` is JVM-only; Spring AOT and GraalVM native-image support are not claimed.
- Custom concrete publisher subtypes are returned unchanged when a compatible wrapper type cannot
  be preserved.

`0.2.x` remains a production-preview line. Work for later releases is tracked in
[ROADMAP.md](../ROADMAP.md).

## Test coverage

Consumer tests start a non-web Spring Boot 3.5.16 application on Java 17 and
invoke a framework `ChatModel` for both versions in the [compatibility table](../README.md#compatibility).
External mode
verifies the resulting span with an application-owned SDK; standalone mode verifies the OTLP path,
authentication and ingestion headers, service resource, and model attributes against a loopback
receiver. The broader adapter behavior is covered by the Java 17/21 starter test matrix. Provider
clients and other Spring Boot 3 minor releases are not part of that runtime smoke.
