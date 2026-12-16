# 0.2.4 release readiness (unreleased)

Product baseline: [`1a7808a`](https://github.com/ChoMinGi/langfuse-otel-java/commit/1a7808aac15c0ab3fc878255d2e5cca1916e1a8e).
The evidence below was collected on `0.2.4-SNAPSHOT`. The versioned 0.2.4 build must pass its own checks before publication.

## Evidence

- [Main CI #150](https://github.com/ChoMinGi/langfuse-otel-java/actions/runs/49694084932) passed all 13 required jobs on its first attempt. The optional live credentialed smoke did not run.
- Java 11/17/21 Core; Java 17/21 Starter for Spring AI 1.0.9/1.1.8 and LangChain4j 1.0.0/1.18.0; packaging, Javadoc, consumer examples, and supply-chain checks passed.
- Langfuse 4.41.0 Core and 4.97.0 framework Docker read-back passed. See [native observation](../native-observation-p0-verification.md), [tools](../native-tool-observability.md), [RAG](../native-rag-observability.md), and [rich telemetry](../rich-model-telemetry.md) for reproducible scope and limits.

## Before publishing

1. Review the [0.2.4 changelog](../../CHANGELOG.md#024) and follow [RELEASING.md](../../RELEASING.md) for the version bump and exact release-commit checks.
2. Obtain a separate release decision before creating the signed tag. Pushing a version tag starts the release workflow and may upload a signed validation candidate to Central.
3. Confirm the dated changelog heading matches the actual release date; refresh and reverify the candidate if the date changes. Keep `first-trace`, `cross-thread-trace` and the Pages installation instructions on 0.2.3 until both 0.2.4 artifacts are visible on Maven Central.
4. Verify the validated deployment and publish only through the documented separate confirmation gate. No tag, signed bundle, Central upload, or publication is asserted by this readiness record.

This is a snapshot baseline verification, not evidence that the final versioned or signed artifacts have been validated. P1-4 and P1-5 are outside this candidate.
