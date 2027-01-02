# Security Policy

## Reporting a Vulnerability

If you discover a security vulnerability, please report it responsibly:

1. **Do NOT open a public issue.**
2. Use [GitHub's private vulnerability reporting](https://github.com/ChoMinGi/langfuse-otel-java/security/advisories/new).
3. Include a description of the vulnerability, steps to reproduce, and potential impact.

We aim to acknowledge reports within 72 hours and provide an initial severity assessment within seven days. These are best-effort targets, not a service-level agreement; the remediation timeline depends on impact and release risk.

## Scope

This library sends trace data to Langfuse via OTLP/HTTP. In `additional` mode,
the extra exporter keeps recognized AI operations, token counts, explicitly
allowed model names and minimal local parent spans. It omits prompt and response
text, arbitrary host attributes, events and resource tags. These rules apply
only to that destination. Review the original APM and any routes in your Collector
separately. See [filtering and sampling](docs/spring-boot.md#boot-3-and-4-in-030).

Core and the Boot 3 adapters can include the following attributes depending on your settings.

| Data Type | When Sent | How to Opt Out |
|-----------|-----------|----------------|
| Prompts & completions | Only when automatic input/output capture is explicitly enabled, or the core fluent API is called explicitly | Keep `langfuse.content.capture-input/output=false` (default) |
| Embedding input text | Only when automatic input capture is explicitly enabled | Keep `langfuse.content.capture-input=false` (default) |
| Image prompts | Only when automatic input capture is explicitly enabled | Keep `langfuse.content.capture-input=false` (default) |
| Servlet principal name or WebFlux user attribute | Only when HTTP context user capture is explicitly enabled | Keep `langfuse.context.capture-user-id=false` (default) |
| Servlet session ID or WebFlux session attribute | Only when HTTP context session capture is explicitly enabled | Keep `langfuse.context.capture-session-id=false` (default) |
| Exception message and stack trace | Only when each exception detail is explicitly enabled | Keep `langfuse.exception.capture-message/stack-trace=false` (default) |
| Token counts | All model calls | Sent when available |
| Model parameters | All model calls | Sent when available |

Automatic content capture is metadata-only by default. Enabling it does not require or install an application redactor: with zero `ContentRedactor` beans, the identity redactor exports enabled content unchanged except for truncation to `langfuse.content.max-length` (default `8192`). Exactly one bean processes content before truncation. Multiple beans fail closed and drop automatic content; a redactor failure or `null` result also drops the affected value. Treat one reviewed, thread-safe redactor as mandatory in production whenever captured content may be sensitive.

Spring AI streaming never retains an unbounded completion. If the raw completion exceeds `langfuse.content.max-length` before terminal redaction, the output attribute is dropped rather than exporting a pre-redaction prefix. This trades long-stream content visibility for a fail-closed privacy boundary.

Legacy core fluent calls such as `LangfuseGeneration.input(value)` are treated as an intentional caller opt-in and do not use the automatic capture policy. The new observation API applies the policy, as described below.

Trace-wide context can include trace name, user/session IDs, tags, metadata, version, release, and
environment. Core copies those values to same-trace descendants created by the library and,
in an owned SDK, to descendants handled by its span processor. Treat every copied field as
exportable data. When an application shares an external OpenTelemetry SDK with multiple exporters,
attributes applied to library/starter spans are available to every configured exporter, not only
Langfuse. Raw spans created by other instrumentation are not modified in external mode unless the
application configures its own propagation.

HTTP session IDs can be bearer credentials in some deployments. Do not enable session capture unless the value is non-secret and approved for export. Prefer an application-defined opaque analytics session identifier set explicitly on a trace.

The [Boot 3 WebFlux filter](docs/spring-boot.md#boot-3-request-filters) now reads
only application-supplied exchange attributes for enabled IDs. The application
must verify their source. Never copy raw headers or cookies into these attributes
or resolve a session solely for telemetry.

Exceptions frequently contain response bodies, prompts, URLs, or credentials. Automatic instrumentation records only `exception.type` by default. Enabling message or stack capture with zero `ExceptionRedactor` beans uses the identity redactor, so the selected details are exported unchanged except for the independent `langfuse.exception.max-length` limit. Exactly one bean processes details before truncation. Multiple beans, redactor failures, or a `null` result fail closed. Treat one reviewed, thread-safe exception redactor as mandatory in production before enabling sensitive details.

Captured stacks contain exception types and frames but omit throwable messages from the top-level exception, causes, and suppressed exceptions. Message capture remains an independent opt-in.

### Explicit observation API (since 0.2.2)

`LangfuseObservation.input(String)` and `output(String)` apply the configured content policy even
though the calls are explicit; both remain disabled by default. Its `fail(Throwable)` records only
the exception type by default. This differs from legacy fluent trace/span/generation input/output,
which still bypass the automatic capture policy. Metadata, names and model names are explicit data
and are not automatically redacted. Context propagation carries metadata, not prompts, responses or
throwables, and does not automatically add metadata to Baggage or HTTP headers.

Nonfatal redactor failures omit the value without logging its original text. Fatal errors raised
by the new observation recording path propagate; the old helpers keep their existing behavior.
The post-redaction length limit does not bound a caller's already-created String or a redactor's
intermediate allocations. SDK limits apply again at export: configure sufficient attribute count
and value-length limits, particularly for structured usage/cost written through other APIs.
Direct writes to raw spans and downstream SDK processors remain outside the observation policy.

### API Keys

- Langfuse public/secret keys are used for OTLP authentication via `Authorization: Basic` header.
- **Never commit keys to version control.** Use environment variables or a secret manager.
- The library does not intentionally log or expose API keys. Standalone mode retains them in process memory as an exporter authentication header for the lifetime of the owned SDK.

### Transport

Standalone communication uses HTTPS/TLS by default. The configured host must be an absolute HTTP(S) URI with a network host and cannot contain user-info, a query, or a fragment. Plaintext HTTP is rejected unless local development explicitly enables `.allowInsecureHttpForDevelopment(true)` or `langfuse.allow-insecure-http-for-development=true`, and even then only `localhost` or literal loopback addresses are accepted. Never combine that option with production credentials.

The standalone transport contract test also verifies that cross-origin redirects do not forward the Basic `Authorization` header. This is a regression guard for the bundled OpenTelemetry HTTP exporter; deployments should still avoid redirects and configure the final HTTPS origin directly.

## Supported Versions

| Version | Supported |
|---------|-----------|
| 0.3.x | Spring Boot 3 with Spring AI 1, Spring Boot 4 with Spring AI 2, and standalone Core |
| 0.2.x | Maintenance for six months from publication of 0.3.0 |
| 0.1.x | No longer maintained |

Maintenance covers critical vulnerabilities and regressions owned by this library.
Upstream dependencies retain their own support lifecycles.

## Release dependency checks

We scan the full aggregate SBOM, including optional and provided dependencies but
excluding tests. After installing all modules locally with Maven, we also scan
four isolated consumer runtime SBOMs.
Each consumer declares just one JAR (Core, shared auto-configuration, Boot 3 starter
or Boot 4 starter) without a parent or imported BOM. These checks cover what the
JAR brings into an application. The application's own platform and features can
introduce additional dependencies.

- **Any runtime HIGH or CRITICAL blocks release without exception.**
- Aggregate-only HIGH or CRITICAL findings also block release by default. A maintainer
  must review the risk and approve the exact release version and complete set of
  aggregate-only HIGH and CRITICAL findings. The approval must be stored outside
  the repository and unexpired at release time. No approval ships with the project.
  See the [release runbook](RELEASING.md#review-the-five-dependency-scans).

### Boot 3 host checks for 0.3.1

Version 0.3.1 compiles shared APIs against Boot 4.2.1 and retains the Boot 3
Actuator health interface. Boot 3 applications still supply their own platform.
The compatibility tests load Boot 3 and Framework 6 separately. Test dependencies
are outside the release SBOM. A clean library scan does not upgrade the versions
in a deployed service. Scan the application's resolved runtime dependencies,
including Spring auto-configuration, Actuator and the web stack. The optional
[host check](consumer-tests/host-security/README.md) runs against an application POM
and blocks on all High or Critical findings. See the
[local comparison](docs/verification/SECURITY-0.3.1.ko.md) for the tested versions.

On 2026-12-29 the full 0.3.1 inventory and all four isolated runtimes passed
without an exception. The Boot 3.5.16 Web MVC and Actuator sample still had
seven High or Critical findings both with and without the starter. CI compares
the two inventories for new findings and verifies the candidate JAR hashes.
Any remaining host findings still block the standalone application check.
**Do not use the library parent as the application's Spring platform.** Importing
`io.github.chomingi:langfuse-otel-java:0.3.1` as the only BOM and declaring all four
Spring dependencies in the table below without versions still selects Boot 3.5.16
and Framework 6.2.19. The application check reproduced all four findings.
Use the appropriate starter and manage Spring with your application's patched
Boot parent or BOM. Verify the effective runtime versions and scan again.

### Boot 3 dependency review for 0.3.0

The 2026-12-28 local build of 0.3.0 used Trivy 0.72.0 with the 01:20 UTC
database. The four isolated consumer runtimes had no High or Critical
findings. The aggregate contained the four entries in the table below.
All four JARs contained the same compiled classes as the revised WebFlux
build. These results do not cover applications that supply their own Spring
dependencies. No exception is granted by this document.

The release maintainer should verify the exact release digest in CI, review
the four findings against the host guidance below, and rerun the five scans
when the Spring baseline changes. Use the patched Boot 3 platform where
available or a supported Boot 4 platform. Do not extend an exception to host
applications or carry it forward to another release.

### Boot 3 host dependencies in 0.3.0-rc.1

The local scan on 2026-12-28 used Trivy 0.72.0 with its 2026-12-25 19:14 UTC
database snapshot and found **four aggregate findings across three CVEs**
on the Boot 3 compatibility baseline. The [local comparison](docs/verification/SBOM-0.3.0-rc.1.ko.md) records all four runtime scans.
The [WebFlux follow-up](docs/verification/WEBFLUX-SESSION-0.3.0.ko.md) compares
the revised starter with RC.1 using the 2026-12-28 01:20 UTC database.
Neither assessment grants release approval.
The starter declares Boot and web APIs as optional, and shared auto-configuration
uses Boot auto-configuration with provided scope. The aggregate marks both
`spring-boot-autoconfigure` and `spring-beans` as required. None of the four exact
component versions below appears in the isolated consumer runtimes. In the
[Boot 3.5.16 sample host](docs/verification/BOOT3-DEPENDENCIES.ko.md), Trivy flagged
`spring-boot-autoconfigure` and `spring-beans` with or without the Langfuse starter.

| Aggregate component | Trivy finding | What to check in the host application |
| --- | --- | --- |
| `spring-boot-autoconfigure` 3.5.16 | CRITICAL [CVE-2026-59414](https://spring.io/security/cve-2026-59414/) | A trailing slash can cause a `PathRequest` authorization rule to miss a protected path. |
| `spring-boot-actuator-autoconfigure` 3.5.16 | CRITICAL [CVE-2026-59414](https://spring.io/security/cve-2026-59414/) | The same mismatch can affect Actuator paths protected through `EndpointRequest`. |
| `spring-beans` 6.2.19 | HIGH [CVE-2026-59282](https://spring.io/security/cve-2026-59282/) | Binding user-controlled property paths to nested fields of a self-populating list's elements can exhaust heap memory. |
| `spring-web` 6.2.19 | HIGH [CVE-2026-47889](https://spring.io/security/cve-2026-47889/) | WebFlux on the Jetty 12 Core reactive adapter can omit `SameSite` when writing response cookies. |

The starter registers an optional health indicator, binds `langfuse` configuration
and reads request context. It does not configure those security matchers or bind
user input to self-populating lists. In the scanned build (`28221be`), opt-in
WebFlux capture could trigger Spring session handling and indirectly affect
response cookies. The revised filter no longer calls `getSession()` or
`getPrincipal()`. The host can still write cookies through the affected adapter.
Review its security rules, binding targets and server adapter before assessing exposure.

**Upgrade the host platform.** For these advisories Spring lists Boot **3.5.18**
and Framework **6.2.20** as the first fixes on their respective lines, both through
Enterprise support. For public fixes, migrate to a supported, patched Boot 4 stack
with the [separate Boot 4 starter](docs/MIGRATION-0.3.md#choose-one-entry-point).
Verify both resolved versions and rescan the application. Updating the Langfuse
starter alone does not patch the host's Spring dependencies.
Keep your existing Boot starter or add `org.springframework.boot:spring-boot-starter`
under your own parent or BOM if Langfuse previously supplied Boot. The Boot 3
starter still provides AspectJ for `@ObserveGeneration`.

## Historical dependency checks (0.2.x)

These results describe earlier builds and scanner databases. They do not establish
the status of 0.3.0 or approve any findings.

### September 2026 dependency hardening (0.2.1)

The `0.2.1` release uses Netty `4.1.138.Final` and Tomcat `10.1.59` while retaining
Spring Boot `3.5.16`. Tomcat `10.1.58` was not released; see the
[Tomcat security advisory](https://tomcat.apache.org/security-10.html).
Web dependencies remain optional. Applications using their own Spring Boot parent or BOM control
their resolved runtime versions; this starter does not override application dependency management.
Until the Boot BOM includes these patches, Boot-parent consumers can set `netty.version` and
`tomcat.version` to these versions, as the examples do. BOM-import consumers must explicitly manage
the Netty BOM and Tomcat embed artifacts. Verify the application dependency tree and security scan.

### October 2026 dependency hardening (0.2.3)

Version 0.2.3 manages Jackson with BOM `2.21.8`. Independent consumers and examples
also select that BOM because an application's dependency management takes precedence over a
library's managed versions. The optional `langfuse-java` prompt client needs the same override;
see `consumer-tests/core-prompt-consumer/pom.xml` for a BOM-import example.

The starter's optional web dependencies are limited to `spring-web`, `jakarta.servlet-api` and
`reactor-core`, which provide the APIs its filters use. It no longer declares the MVC or WebFlux
server starters. WebFlux remains a **test-scope** dependency for Boot 3 reactive auto-configuration
compatibility checks. Test dependencies are not inherited by consumers. This reduces the
library's published dependency graph; it does not fix an application's existing web dependencies.

Local verification on 2026-10-18 used Trivy `0.72.0` and the database updated at
`2026-10-18T00:43:37Z`. The aggregate release SBOM, including optional dependencies and excluding
test scope, changed from **5 HIGH / 4 CRITICAL findings to 0 / 0**. One MEDIUM Log4j API finding
remains. `./mvnw -B -ntp -Pquality,release -Dgpg.skip=true clean verify` passed with 362 tests
reported (2 skipped), API compatibility checks, coverage gates, SpotBugs and license checks.
Re-scan at release time; this is dated evidence for the library graph, not a whole-repository or
downstream application security certification.

### Spring 6.2 web framework limitations

As checked on 2026-10-18, Spring lists these fixes in **7.0.9 (OSS)** or **6.2.20 (enterprise only)**:

| Advisory | Affected behavior |
|---|---|
| [CVE-2026-47884](https://spring.io/security/cve-2026-47884/) | MVC `XsltView` with an implicit view name and a wildcard mapping |
| [CVE-2026-47890](https://spring.io/security/cve-2026-47890/) | MVC/WebFlux SSE rendering of attacker-controlled view fragments |
| [CVE-2026-47892](https://spring.io/security/cve-2026-47892/) | WebFlux functional endpoints deployed with `DispatcherServlet` |

The scanner labels these findings CRITICAL; Spring labels them MEDIUM, LOW and MEDIUM,
respectively. Keep the scanner's blocking threshold unchanged and assess the application-specific
preconditions rather than treating the severity disagreement as a fix.

The Boot 3 web examples and the starter's WebFlux test dependency still resolve affected Spring
6.2.19 modules. They are not covered by a clean **published-library** SBOM result. The library's
filters do not implement the affected view/rendering/router features. An application that adds
MVC/WebFlux must independently review its configuration and use supported patched framework
versions. A fully patched public web stack requires a coordinated Boot 4 migration; overriding
only the Framework version under Boot 3 is not a supported migration. No vulnerability exclusions
or severity downgrades were used in this check.
