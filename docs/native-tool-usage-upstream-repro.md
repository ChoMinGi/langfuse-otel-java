# Spring AI OpenAI internal Tool Calling: cumulative usage in per-call observations

This is an independent reproduction of upstream behavior, not a filed issue.
The test loads official Spring Boot/Micrometer tracing only. It does not load
the Langfuse starter or contact a hosted model.

```bash
for spring_ai in 1.0.9 1.1.8; do
  ./mvnw -B -ntp -pl langfuse-otel-spring-boot-starter -am \
    -Dspring-ai.version="$spring_ai" -Dsurefire.failIfNoSpecifiedTests=false \
    -Dtest=SpringAiNativeToolWorkflowTest#officialInternalLoopReportsCumulativeUsageWithoutLoadingTheStarter clean test
done
```

For an independent port to Spring AI: attach an in-memory OTel exporter to the
official tracing handler, point a real OpenAiChatModel at a loopback provider,
enable the default internal tool loop, and register one deterministic function.
The first HTTP response requests that function and reports 5 input / 3 output
tokens. The second request contains its original tool call ID and result; the
second HTTP response returns a final answer and 11 input / 7 output. Assert
two provider requests, one callback invocation, and two native chat observations.
Compare each raw provider usage to `gen_ai.usage.input_tokens` and
`gen_ai.usage.output_tokens` on the matching native span.

| Round | Provider tokens | Native Observation tokens |
| --- | ---: | ---: |
| Tool call requested | 5 / 3 | 5 / 3 |
| Final answer | 11 / 7 | 16 / 10 |
| Sum of two rounds | 16 / 10 | 21 / 13 |

The model's returned cumulative usage can be useful to the application; the issue
is its use as the usage of an individual native model observation. A compatible
upstream fix could keep the returned cumulative response but expose explicit
per-attempt usage separately in the observation context, using it for the native
per-call attributes. Keep missing usage absent and test streaming usage and
retry semantics separately. A distinct upstream extension could expose the actual
provider Tool Call ID on ToolCallingObservationContext before observation stop;
consumers cannot recover it from an independently observed tool invocation.
No upstream issue or pull request has been opened.
