# Packaged Spring consumer tests

These applications resolve the installed release candidate from Maven. They have no reactor dependency on the repository sources or on the experimental starters. Each application uses its own Spring Boot dependency management. Boot 3 supplies Actuator and Micrometer's OpenTelemetry bridge. Boot 4 gets host tracing through the Boot 4 starter. The LangChain4j applications declare the native observation module.

Run from the repository root. Use the same writable Maven repository for installation and the consumer matrix.

```bash
export PROBE_OUTPUT="$PWD/consumer-tests/dual-spring/.probe-output"
./mvnw -Dmaven.repo.local="$PROBE_OUTPUT/m2" -DskipTests install
bash consumer-tests/dual-spring/matrix.sh
```

The matrix uses JDK 17 and 21. On macOS it discovers the JDKs with java_home. Elsewhere set JDK_17_HOME and JDK_21_HOME. Set PROBE_JDKS=17 for a single pass, PROBE_OFFLINE=true for a warm local cache, and PROBE_TAIL to use additional read-only Maven repositories. The runner saves per-case logs and results.tsv under PROBE_OUTPUT.

- `consumer` exercises Spring AI 1.0.9 and 1.1.8 on Boot 3, and 2.1.1 on Boot 4. It checks both OTLP destinations, late parent handling across flushes, rejection recovery, missing credentials, opt-out, external ownership and standalone export with a zero host sample rate.
- `lc-consumer` checks an application-defined LangChain4j model with and without a pre-existing native listener.
- `lc-vendor` invokes the vendor's model through its own Spring starter.
- `mixed` invokes both clients under one business operation. The application gives its LangChain4j model a distinct bean name. A control omits the library and this application override to reproduce the two upstream OpenAI starters' bean-name collision.

With a zero host root sample rate, additional mode sends no model spans. Standalone mode emits a direct SDK span and one generation. Boot 3's decorator puts the sampled generation in scope. Its native child spans may reach APM through parent-based sampling. The test walks each APM parent chain back to the generation. Boot 4's standalone handler leaves the host context alone and emits no APM spans in this scenario.

All model and OTLP HTTP requests target local fixtures. These tests inspect serialized OTLP messages. They do not verify ingestion by a Langfuse server.
