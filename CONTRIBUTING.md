# Contributing

Bug reports, installation feedback, documentation fixes, and code contributions are welcome.

## Where to start

- Ask in [Q&A](https://github.com/ChoMinGi/langfuse-otel-java/discussions/categories/q-a) or
  [suggest an idea](https://github.com/ChoMinGi/langfuse-otel-java/discussions/categories/ideas). English and Korean are both welcome.
- Try the [first trace](https://chomingi.github.io/langfuse-otel-java/#first-trace) and
  [tell us how it went](https://github.com/ChoMinGi/langfuse-otel-java/issues/new?template=first_trace_feedback.yml).
- Browse [good first issues](https://github.com/ChoMinGi/langfuse-otel-java/issues?q=is%3Aissue%20is%3Aopen%20label%3A%22good%20first%20issue%22)
  or the [roadmap](ROADMAP.md). If the scope is unclear, ask on the issue.
- Follow our [code of conduct](CODE_OF_CONDUCT.md). Use the [security policy](SECURITY.md)
  for private vulnerability reports.

## Before you start

Small documentation fixes and standalone examples can go straight to a pull request
unless the issue asks for discussion first.

For new features, changes to runtime behavior or public APIs, and issues marked
**Before you start**, agree on the approach with a maintainer first.

1. Find the relevant issue or open one if none exists. Check whether someone is already working on it.
2. Leave a short comment describing what you plan to change and how you'll test it.
   For example, “I'll check whether the span is recording before buffering a response and
   use a counting redactor to test both streaming and non-streaming calls.”
3. Wait for a maintainer to confirm the approach and assign the issue to you before
   starting implementation or opening a pull request.

A comment like “I'd like to work on this” shows interest but doesn't reserve the issue.
If you're unsure how to approach it, ask in the issue. A few sentences are enough.

For a documentation-only change, preview the edited pages and check the links.
For a change in behavior, add a focused test and run the applicable checks below.

## Development setup

Use Java 17 or newer. The Maven Wrapper pins the Maven version used by CI, so a system Maven
installation is not required. On Windows, replace `./mvnw` with `mvnw.cmd`.

For a fast unit-test run:

```bash
./mvnw -B -ntp test
```

Before opening a pull request:

```bash
./mvnw -B -ntp clean verify
```

`clean verify` runs unit and packaged-JAR tests, coverage checks, warning-free Javadocs, and
binary/source API compatibility against the `api.compatibility.baseline` in [pom.xml](pom.xml)
(currently `0.2.3`). Coverage reports are written under each module's
`target/site/jacoco` directory.

The projects under `consumer-tests` build separately from the library. After changing
framework adapters, auto-configuration, or dependency metadata, install the reactor artifacts and
run the framework, prompt, and observation consumers:

```bash
./mvnw -B -ntp -DskipTests -Djacoco.skip=true install
./mvnw -B -ntp -f consumer-tests/spring-boot-consumer/pom.xml verify
./mvnw -B -ntp -f consumer-tests/langchain4j-spring-boot-consumer/pom.xml verify
./mvnw -B -ntp -f consumer-tests/core-prompt-consumer/pom.xml verify
./mvnw -B -ntp -f consumer-tests/core-observation-consumer/pom.xml verify
```

The full baseline/latest framework commands used for a release are listed in
[RELEASING.md](RELEASING.md#prepare-the-release-commit).

## Langfuse integration checks

For the observation API and published first-trace example, run the same Langfuse 4.41.0 check
used by CI:

```bash
bash experiments/core-preflight/docker/run.sh
```

It uses a disposable Langfuse stack, project keys, and a TLS proxy. Prerequisites and cleanup
details are in the [runner guide](experiments/core-preflight/README.md).

The older framework check covers Spring AI and LangChain4j model beans:

```bash
./e2e/langfuse-docker/run.sh
```

This starts a digest-pinned Langfuse `v4.0.0-rc.2` stack with disposable project keys and a local
TLS proxy, then runs the Spring AI and LangChain4j consumer tests. It needs Docker, Java 17,
`curl`, `jq`, `openssl`, and `keytool`, but no Langfuse Cloud credentials. The stack uses an
isolated Compose project and is removed with its volumes when the command exits.

## Boot 3 dependency check

After installing the reactor, run `./mvnw -f consumer-tests/boot3-dependency-consumer/pom.xml verify`.
This consumer resolves the published shape of the Boot 3 starter without a parent or BOM.
It requires Core and AspectJ and fails on transitive Spring Boot or Spring Framework artifacts.
The separate application smoke tests load the starter in real Boot applications.

Version 0.3.1 compiles the shared Spring APIs against Boot 4.
The Boot 3 starter keeps the Boot 3 Actuator health SPI. Its unit tests run with
Boot 3 and Spring Framework 6 because Spring AI 1.x calls APIs removed in Spring 7.
The packaged consumer matrix tests complete application BOMs on both Boot lines.

To check a licensed Boot 3 platform available through your Maven settings, set the
Boot 3 Actuator and Framework 6 test versions together. Use the Framework version
managed by the selected Boot BOM. The following example assumes Boot 3.5.18 and
Framework 6.2.20 are available.

```sh
./mvnw -Dspring-boot3.version=3.5.18 -Dspring-framework6.version=6.2.20 -Pquality clean install
./mvnw -Dspring-boot3.version=3.5.18 -f consumer-tests/dual-spring/consumer/pom.xml clean verify
```

The first command leaves the Boot 4 compile BOM unchanged. The second selects the
consumer's Boot 3 BOM. The baseline sample applications retain their own parents.
Check the resolved Boot and Framework versions and scan the application separately.

## Other checks

The quality profile adds static analysis, dependency-license checks and an aggregate
CycloneDX SBOM. Installing locally lets four isolated Maven consumers resolve the JARs
and generate independent runtime SBOMs. See [the release runbook](RELEASING.md#review-the-five-dependency-scans)
to run Trivy and evaluate the resulting reports.

```bash
./mvnw -B -ntp -Pquality -DskipTests -Djacoco.skip=true \
  -Dmaven.javadoc.skip=true clean install
python3 -B .github/scripts/runtime_sboms.py
python3 -B .github/scripts/test-sbom-gate.py
```

The starter excludes the redundant `aopalliance:aopalliance:1.0` JAR from the optional
`micrometer-tracing-bridge-otel → micrometer-tracing → aopalliance` dependency chain.
The application's `spring-context → spring-aop` dependency already provides
`org.aopalliance`, including `MethodInvocation` used by Micrometer's annotation support
and the interceptor interfaces used by this starter. The
[AOP Alliance project](https://aopalliance.sourceforge.net/) and
[published POM](https://repo.maven.apache.org/maven2/aopalliance/aopalliance/1.0/aopalliance-1.0.pom)
identify the standalone artifact as Public Domain, not CC0. The exclusion removes a duplicate
JAR from dependency resolution; it does not add a license alias, change the allowlist,
or suppress a vulnerability finding.

To verify that Spring AOP remains and the standalone JAR is absent from the reactor:

```bash
./mvnw -B -ntp -Pquality dependency:tree -Dverbose \
  -Dincludes=io.micrometer:micrometer-tracing-bridge-otel,io.micrometer:micrometer-tracing,aopalliance:aopalliance,org.springframework:spring-aop
```

Live integration tests require Langfuse credentials:

```bash
export LANGFUSE_PUBLIC_KEY=pk-lf-...
export LANGFUSE_SECRET_KEY=sk-lf-...
export LANGFUSE_HOST=https://cloud.langfuse.com

./mvnw -B -ntp test -pl langfuse-otel-core -am \
  -Dtest.excludedGroups= -Dgroups=integration -DfailIfNoTests=true
```

CI runs live export tests only when `LANGFUSE_INTEGRATION_ENABLED=true`. Once enabled, missing
credentials fail the integration status job instead of silently skipping it.

## Repository layout

| Path | Purpose |
|------|---------|
| `langfuse-otel-core` | Framework-neutral Java 11 tracing API and standalone exporter |
| `langfuse-otel-spring-boot-starter` | Java 17 Spring AI and LangChain4j auto-configuration |
| `examples` | First-trace application and Spring AI/LangChain4j examples |
| `consumer-tests` | Independent user-flow builds outside the reactor |
| `experiments/core-preflight` | Observation contract checks and Langfuse 4.41.0 read-back |
| `experiments/core-operations` | Export failure, queue, retention, and load checks |
| `e2e/langfuse-docker` | Framework model read-back against Langfuse 4.0.0-rc.2 |

## Guidelines

- Keep pull requests focused and add tests for changed behavior.
- Keep the core module compatible with Java 11 and the starter with Java 17.
- Follow the existing style: no Lombok and no comments that repeat the code.
- Do not commit credentials or captured model data.

## Adding 0.2.x auto-instrumentation

The current Boot 3 adapter line uses tracing decorators and type-preserving Spring proxies:

1. Add a `Tracing*Model` decorator for the framework model interface.
2. Register it through the appropriate auto-configuration and shared model post-processor.
3. Keep framework dependencies optional.
4. Preserve provider extension methods and concrete injection where proxying is safe.
5. Cover success, setup failure, delegate failure, and any asynchronous terminal paths.

Streaming adapters create state per subscription or invocation and use raw OpenTelemetry spans
with short-lived scopes at callback boundaries. See the
[asynchronous lifecycle design](docs/DESIGN.md#asynchronous-observation-and-context-lifecycle).

## Releasing

Maintainers must follow [RELEASING.md](RELEASING.md). A Maven Central `VALIDATED` candidate is not
public, and a Central upload job must not be rerun before checking the Publisher Portal.
