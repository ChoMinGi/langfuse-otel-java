# Spring AI per-call usage validation

This is a packaged consumer check for Spring AI OpenAI 1.0.9 on JDK 17. It starts
two Boot application contexts with the same local, synthetic HTTP responder.
Spring AI's `OpenAiChatAutoConfiguration` supplies both the client and the model.
The fixture supplies the registry, tracing, tool manager, retry policy and HTTP
error handler. It never calls the instrumentation helper. The only setting
that changes between the runs is `langfuse.spring-ai.usage-validation`.

## Run

From the repository root, use JDK 17, Python 3 and the Maven wrapper. Use a
clean checkout of the candidate to avoid reusing an older RC's JARs.

```sh
./mvnw -B -ntp clean verify
./mvnw -B -ntp org.apache.maven.plugins:maven-dependency-plugin:3.8.1:get \
  -Dartifact=org.springframework.ai:spring-ai-starter-model-openai:1.0.9
python3 experiments/spring-usage-integrity/run-probe.py
```

The second command prepares the OpenAI, tool and retry auto-configuration
JARs. Skip it when those three artifacts are already cached. The probe uses
the verified reactor's Surefire dependency classpath, excluding class directories
and substituting the packaged Core, shared auto-configuration and Starter JARs. Use `--build` for an
isolated reactor directory and `--repository` for a nondefault Maven cache.
The consumer uses an in-memory span exporter and loopback HTTP only.

## Observations

| Validation | First chat | Second chat | Trace sum | Returned application total | Tool calls |
|---|---:|---:|---:|---:|---:|
| Off | 8 | 26 | 34 | 26 | 1 |
| On | 8 | 18 | 26 | 26 | 1 |

See [configuration and diagnostic attributes](../../docs/spring-boot.md#per-call-openai-usage).
The regression suite also covers the RAG control, two-round SSE, cross-request
isolation, cancellation, missing provider data and retry semantics. For a
dedicated server check, the 4.97.0 Docker runner now compares the baseline
and validated RAG traces. The packaged probe does not establish ingestion,
storage or provider invoice correctness.
