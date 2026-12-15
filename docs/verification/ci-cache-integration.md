# Maven cache and P1-3 integration verification

This is a validation-only branch from product HEAD `6cf5284e5600a31b2eb05851d351382927d6ede3`.
It applies the CI changes from `acae7899fb2c00ae083c583de78d413ec610e802` without changing product sources, tests, or release workflow.
The branch triggers the same required gates as P1-3 plus the wrapper-prime job and cache fixture tests.
Framework Docker E2E retains Langfuse 4.97.0, the exact checkout ref, and the sanitized trace, authentication, Tool, and RAG evidence checks.
Core Docker E2E, Consumer Examples, package/Javadoc/coverage, the JDK/framework matrix, and supply-chain gates remain required.
No release action is triggered by pushing this branch.

## Independent baseline (#60)

[CI #135](https://github.com/ChoMinGi/langfuse-otel-java/actions/runs/49523389537) on one HEAD:
cold attempt 1, one cold Starter scope completed in attempt 2 after dependency BOM HTTP 429,
and full warm attempt 3. The 12 dependency scopes retained 1,271,686,426 cold release bytes
and 0 new warm bytes; this counts artifact bytes retained by job, not HTTP transfer bytes.
The summed work windows were 718.3s cold and 522.6s warm (27.2% less).
These windows exclude cache restore/save, Wrapper setup, and the failed 429 attempt.
They are not overall CI wall time. No 429 was observed in that warm comparison.

## Integrated protocol

Keep the Git SHA, workflow, and branch ref fixed. Run cold on a fresh validation cache namespace;
then rerun the shared distribution job with all downstream jobs to reuse the populated caches.
Record initial failures separately, including HTTP status, failing phase and a targeted recovery
if needed. Compare successful equivalent work windows, not failed attempts or wall clock.
Record wrapper origin bytes, dependency cache hits and newly retained bytes separately.
A passing run does not establish that Central throttling has been eliminated.

## Integration preflight

The staged diff against P1-3 contains only four CI workflows, two composite actions,
four CI helper/test scripts, and this note. The original workflow test commands,
Langfuse version/ref inputs, and evidence extractors are retained. All six Wrapper
fixture cases and three dependency-cache fixture cases passed locally. The branch-only
Wrapper key namespace prevents an inherited default-branch archive from masking a cold start.
