# Upgrading to 0.3.x

Version 0.3.0 combines the fixes planned for 0.2.5 with a separate Boot 4 starter
and a way to send selected AI spans to Langfuse alongside an existing APM.
You can upgrade Core or the Boot 3 starter independently of a Boot 4 migration.

If you already use 0.3.0, keep the same starter and configuration. The 0.3.1
patch changes the Spring dependencies used to compile the library. It leaves
your application's Spring platform in place. [Scan the deployed runtime dependencies](../consumer-tests/host-security/README.md)
and apply Spring updates separately. Use your own patched Spring Boot platform
for dependency management. The library's parent POM preserves Boot 3 versions
for compatibility and [can still select affected Spring versions](../SECURITY.md#boot-3-host-checks-for-031).

## Choose one entry point

Use group `io.github.chomingi` and version `0.3.1`. The starters pull in
the shared autoconfiguration module automatically.

| Application | Artifact | Upgrade action |
| --- | --- | --- |
| Plain Java 11+ | `langfuse-otel-core` | Keep your existing builder and SDK ownership. |
| Boot 3, Java 17+ | `langfuse-otel-spring-boot-starter` | Keep your application's Boot starter and dependency management. |
| Boot 4, Java 17+ | `langfuse-otel-spring-boot4-starter` | Replace the Boot 3 artifact, use native observations, and review the export mode. |

**Boot 3 dependency change.** If the Langfuse starter previously supplied
Spring Boot for the entire application, add `org.springframework.boot:spring-boot-starter`
under your own Boot parent or BOM. An existing web or batch starter already
supplies Boot. AspectJ remains included for `@ObserveGeneration`.

Boot 4 uses native observation handlers. Applications relying on Boot 3 model
decorators, `@ObserveGeneration`, request filters or per-call usage correction
should keep the Boot 3 starter until they have replaced those integrations.

## Migrate Boot 3 WebFlux request IDs

If you enabled `langfuse.context.capture-user-id` or `langfuse.context.capture-session-id`,
update your WebFlux application **before upgrading**. Keep the corresponding flag
enabled and supply a trusted, nonblank `String` in an earlier filter using
`LangfuseReactiveContextFilter.USER_ID_ATTRIBUTE` or
`LangfuseReactiveContextFilter.SESSION_ID_ATTRIBUTE`. See the
[filter ordering example](spring-boot.md#boot-3-request-filters).

The WebFlux filter no longer resolves the principal or session. Without a supplied
ID, the corresponding field is omitted. Use IDs already available to your server.
Do not start a session lookup for telemetry. Servlet behavior is unchanged.

## Choose the export path before sending traffic

Boot 3 `auto` continues to reuse a single unambiguous OpenTelemetry bean or
create an owned SDK if none exists. Boot 4 `auto` enables `additional` when
Langfuse credentials are configured and uses `external` otherwise.

- If your Collector already sends traces to Langfuse, set
  `langfuse.otel-mode=external` explicitly to avoid duplicate delivery.
- For independent SDK sampling, use `standalone`. Boot 4 maps native chat and
  embedding observations to the owned SDK.
- To keep your existing APM and add a filtered destination, use `additional`.
  Boot 3 requires Actuator and the Micrometer OpenTelemetry bridge in the
  application. The Boot 4 starter includes both.

```yaml
langfuse:
  otel-mode: additional
  host: ${LANGFUSE_HOST}
  public-key: ${LANGFUSE_PUBLIC_KEY}
  secret-key: ${LANGFUSE_SECRET_KEY}
  allowed-models: gpt-4o-mini
```

Replace the sample model with an approved name or omit the list to suppress
model names. The additional destination omits prompts, responses and arbitrary
host metadata. Your existing APM retains its original data and sampling policy.
Unsampled calls never enter the additional exporter. It can match up to 4,096
missing local parent IDs for 60 seconds across batches. Queue overflow,
unmatched parents and delivery failures can still leave gaps.

For LangChain4j native chat, include the matching `langchain4j-observation`
module. If both OpenAI provider starters register `openAiChatModel`, give one
model a distinct bean name as in the [mixed consumer](../consumer-tests/dual-spring/mixed/).

## Check dashboards and usage

- Count embeddings under `embedding`. The Boot 3 chat decorators now timestamp
  the first non-empty text chunk, including whitespace. Textless streams leave
  that timestamp unset.
- On Boot 3 with Spring AI 1.x native instrumentation and external export, enable
  [per-call OpenAI usage validation](spring-boot.md#per-call-openai-usage) to
  distinguish provider counts from cumulative tool-loop totals. Two calls of
  8 and 18 tokens can appear as 8 and 26 in framework observations. With verified
  counts the spans report 8 and 18 while the application still receives 26.
  Boot 4 and `additional` preserve the counts the framework reports.
- Core isolates request metadata across callbacks and ignores capture on
  non-recording spans. Copy `LangfuseContext.getTags()` before modifying it.
  Check `getStatus().getShutdownState()` separately from the last flush result.
  Successful shutdown alone cannot confirm storage in Langfuse.

## Verify the upgrade

Send a synthetic request and compare its trace ID, parent links and token counts
in your APM and in Langfuse. Confirm that only intended data reaches Langfuse.
The [installed consumer checks](../consumer-tests/dual-spring/README.md) inspect
outgoing requests. Check actual storage separately in your project.
Review the [host patch requirements](../SECURITY.md) and scan the application's
resolved dependencies before deployment.
