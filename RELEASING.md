# Release Runbook

This runbook uses `0.3.1` as the **final version example**. Keep candidates local.
Do not push a candidate tag or publish a candidate build. A signed final tag starts
[release.yml](.github/workflows/release.yml), which validates one signed bundle with
`autoPublish=false` and creates a draft GitHub release. Central publication and
publishing the GitHub draft are separate maintainer decisions.

## One-time repository setup

1. Create a protected GitHub environment named `central-validation`.
2. Add required reviewers and restrict deployment branches/tags to the release policy.
3. Prefer environment-scoped `CENTRAL_USERNAME`, `CENTRAL_TOKEN`, `GPG_PRIVATE_KEY`, and `GPG_PASSPHRASE` secrets.
4. Protect `main` and release tags. Require the quality, `verify`, supported Java/framework
   matrix, and consumer checks on `main`.
5. Set the repository variable `LANGFUSE_INTEGRATION_ENABLED=true` only when maintained live-export credentials are available. When enabled, incomplete credentials fail CI. When disabled, CI records that the export smoke was not run. This smoke exercises export and flush but does not perform Langfuse ingestion read-back.

GitHub creates an unprotected environment automatically when a workflow first references an unknown name. Confirm the protection rules before pushing a release tag.

## Prepare the release commit

All five coordinates use `io.github.chomingi` and must carry the same version.

| Artifact | Packaging | Purpose |
| --- | --- | --- |
| `langfuse-otel-java` | POM | Reactor parent |
| `langfuse-otel-core` | JAR | Standalone Java SDK |
| `langfuse-otel-spring-autoconfigure` | JAR | Shared dependency of the starters |
| `langfuse-otel-spring-boot-starter` | JAR | Boot 3 starter |
| `langfuse-otel-spring-boot4-starter` | JAR | Boot 4 starter |

When the candidate is ready for final review, prepare one release commit on a branch.

1. Set the root version and all four module parent versions to `0.3.1`. Fix
   `project.build.outputTimestamp` to a stable UTC value for the release.
2. Align `langfuse-otel.version` in the three framework examples (Spring AI, Spring AI
   Ollama and LangChain4j), the eight `consumer-tests` projects (including
   `boot3-dependency-consumer`, `dual-spring`, `host-security/boot3` and
   `host-security/boot4`), `experiments/core-preflight`
   and `experiments/core-operations`. Keep `first-trace` and `cross-thread-trace`
   on a publicly resolvable version until publication.
3. Finalize both READMEs, `SECURITY.md` and the [migration guide](docs/MIGRATION-0.3.md).
   Remove candidate instructions. Check the Core and both starter dependency blocks
   in `README.md` for `0.3.1`.
4. Move the unreleased changes into
   `## [0.3.1] - YYYY-MM-DD` in `CHANGELOG.md` using the agreed release date.
   Keep an empty `## [Unreleased]` section above it.

Run from the repository root with Bash, JDK 17 and `JAVA_HOME` set to that JDK.

```bash
set -euo pipefail
./mvnw -B -ntp clean verify
./mvnw -B -ntp -Pquality,release -Dgpg.skip=true -DskipTests \
  -Djacoco.skip=true -Dmaven.javadoc.skip=true clean install
python3 -B .github/scripts/runtime_sboms.py
for example in spring-ai-example spring-ai-ollama-example langchain4j-example; do
  ./mvnw -B -ntp -f "examples/$example/pom.xml" -DskipTests verify
done
for consumer in boot3-dependency-consumer spring-boot-consumer \
  langchain4j-spring-boot-consumer core-prompt-consumer core-observation-consumer; do
  ./mvnw -B -ntp -f "consumer-tests/$consumer/pom.xml" clean verify
done
./mvnw -B -ntp -f consumer-tests/spring-boot-consumer/pom.xml -Dspring-ai.version=1.1.8 clean verify
./mvnw -B -ntp -f consumer-tests/langchain4j-spring-boot-consumer/pom.xml -Dlangchain4j.version=1.18.0 clean verify
PROBE_OUTPUT="$(mktemp -d)" PROBE_JDKS=17 JDK_17_HOME="$JAVA_HOME" \
  bash consumer-tests/dual-spring/matrix.sh
./mvnw -B -ntp -f experiments/core-operations/pom.xml verify
```

## Review the five dependency scans

[quality.yml](.github/workflows/quality.yml) installs the candidate, builds a bare Maven
consumer for each of the four JARs and keeps the full CycloneDX 1.6 aggregate.
The consumer SBOMs are CI evidence. The full aggregate is still attached to the release.
Run the following from the repository root after the commands above, with Trivy 0.72.0
and no local Trivy suppression files. The first scan refreshes the database. The four
consumer scans reuse it. Maven alone only generates the inventories.

```bash
set -euo pipefail
unset SBOM_COMPATIBILITY_APPROVAL
export TRIVY_CACHE_DIR="$(mktemp -d)"
trivy sbom --scanners vuln --list-all-pkgs --format json \
  --output target/trivy-vulnerabilities.json target/bom.json
cp "$TRIVY_CACHE_DIR/db/metadata.json" target/trivy-db.json
for dir in target/runtime-sbom/*; do
  trivy sbom --scanners vuln --list-all-pkgs --skip-db-update --skip-java-db-update \
    --offline-scan --format json --output "$dir/trivy-vulnerabilities.json" "$dir/bom.json"
done
python3 -B .github/scripts/test-sbom-gate.py
python3 -B .github/scripts/sbom_gate.py
python3 -B consumer-tests/host-security/test_check.py
python3 -B consumer-tests/host-security/compare.py
```

The [host comparison](consumer-tests/host-security/README.md) uses the same
database to check each sample with and without its starter. Review all four
results under `target/host-security/`. New High or Critical findings fail CI.
Existing host findings remain visible and require application updates.

Read `target/sbom-gate.json` alongside the five raw Trivy reports, the component
inventories and the Maven JSON dependency trees in `target/runtime-sbom/`.
Exit code 2 indicates missing or inconsistent evidence. Exit code 1 blocks release.

| Decision | Action |
| --- | --- |
| `BLOCK_RUNTIME` | Fix the dependency. No exception is available. An aggregate finding on any runtime package at that version also blocks, even when the scans disagree. |
| `REVIEW_REQUIRED` | Resolve the findings or have a maintainer review every aggregate-only High and Critical finding. Keep release blocked while review is pending. |
| `PASS_WITH_REVIEW` | Verify the linked risk decision and expiry before granting the separate publication approval. |
| `PASS` | No High or Critical findings in any of the five reports. Continue with the other release checks. |

### Accepting a compatibility risk

First verify the conditions in [SECURITY.md](SECURITY.md#release-dependency-checks).
Record the component versions, whether affected code is used, host guidance, owner,
fix plan and a time limit in the review. Examine the actual consumer trees even if
the aggregate labels a dependency optional. The unmodified scans remain available
for review. No approval is included in this repository.

Only a maintainer authorized to accept that residual risk should set the **repository
Actions variable** `SBOM_COMPATIBILITY_APPROVAL`. Use a single JSON object with these
fields. Keep the record public-safe. The trust boundary is write access to that variable.
The workflow validates the record's structure and scope and does not authenticate
the named reviewer or fetch the referenced page.

| Field | Meaning |
| --- | --- |
| `digest` | Exact `reviewDigest` from the trusted workflow for the release. It covers the release version, four JAR hashes, resolved runtime package versions and the complete set of aggregate High and Critical findings. |
| `reviewer` | GitHub login of the maintainer who accepted the risk |
| `reference` | HTTPS link to the documented impact assessment and approval |
| `reviewed` | First valid UTC date in YYYY-MM-DD form |
| `expires` | First invalid UTC date in YYYY-MM-DD form |

A missing, mismatched or expired record leaves the findings blocked. Remove the
variable to revoke approval and cancel any pending runs that already read it.
Run a fresh check after a change. An RC review cannot authorize the final version.
Merge through normal `main` protections and wait for required checks.

## Verify both Docker stacks on the final commit

Use a clean checkout of the final `origin/main` commit with Docker Compose, JDK 17
and jq. Run the disposable stacks sequentially. The tag workflow repeats both
checks on the signed commit before it can upload to Central.

```bash
set -euo pipefail
git fetch origin main
test -z "$(git status --porcelain)"
release_sha="$(git rev-parse HEAD)"
test "$release_sha" = "$(git rev-parse origin/main)"
./mvnw -B -ntp -pl langfuse-otel-core -am -DskipTests -Djacoco.skip=true install
bash experiments/core-preflight/docker/run.sh

bash e2e/langfuse-docker/test-evidence.sh
evidence="$(mktemp -d)"
LANGFUSE_E2E_VERSION=4.97.0 bash e2e/langfuse-docker/run.sh | tee "$evidence/framework.log"
jq -Rnec -f e2e/langfuse-docker/rich-evidence.jq \
  "$evidence/framework.log" > "$evidence/rich.jsonl"
jq -Rnec --arg commit "$release_sha" -f e2e/langfuse-docker/dual-evidence.jq \
  "$evidence/framework.log" > "$evidence/dual.jsonl"
```

- [Langfuse 4.41.0](.github/workflows/observation-e2e.yml) reads back four Core
  traces with capture enabled and disabled, checking the commit, version, hierarchy,
  metadata, usage and root I/O. It also exercises the public first-trace example.
  Retain `experiments/core-preflight/target/live-*.json`, the test reports and
  `examples/first-trace/target/first-trace.json`.
- [Langfuse 4.97.0](.github/workflows/docker-e2e.yml) checks framework traces,
  authentication, tool calls, RAG, native-rich telemetry and both starters.
  Require two distinct native-rich traces per Spring AI version (four total)
  and one trace each for Boot 3 and Boot 4 on the exact SHA, each reporting
  11 input and 7 output tokens. Archive only the sanitized JSONL evidence.
  Keep raw logs private.

## Optional shared-project canary

Use a dedicated project with maintained credentials for this additional check.
Both Docker checks remain mandatory.

Set `LANGFUSE_PUBLIC_KEY` and `LANGFUSE_SECRET_KEY` in the environment before running the canary.
`LANGFUSE_HOST` is optional. Do not enable shell tracing while credentials are set.

Run the release canary from a clean checkout of the same commit now at `origin/main`. It exports one
root, one generic child, and one generation with unique I/O and trace-wide fields. The canary uses
strict construction and fails unless the local export and flush both succeed.

```bash
git fetch origin main
test -z "$(git status --porcelain)"
release_sha="$(git rev-parse HEAD)"
test "$release_sha" = "$(git rev-parse origin/main)"
release_short_sha="$(git rev-parse --short=12 HEAD)"

export LANGFUSE_CANARY_COMMIT="$release_sha"
LANGFUSE_CANARY_MARKER="v0.3.1-${release_short_sha}-$(date -u +%Y%m%dT%H%M%SZ)"
export LANGFUSE_CANARY_MARKER
canary_from="$(date -u +%Y-%m-%dT%H:%M:%S.000Z)"

./mvnw -B -ntp -pl langfuse-otel-core -am test \
  -Dtest.excludedGroups= \
  -Dgroups=release-canary \
  -DfailIfNoTests=true \
  -Dtest=LangfuseV4CanaryIntegrationTest \
  -Dlangfuse.canary.release=0.3.1

canary_to="$(date -u +%Y-%m-%dT%H:%M:%S.999Z)"
canary_name="langfuse-otel-java-v4-canary-${LANGFUSE_CANARY_MARKER}"
```

Read the root back through Observations API v2, then fetch all rows by its `traceId`. The temporary
curl configuration keeps credentials out of the command line.

```bash
canary_host="${LANGFUSE_HOST:-https://cloud.langfuse.com}"
canary_host="${canary_host%/}"
canary_curl_config="$(mktemp)"
canary_root_json="$(mktemp)"
canary_trace_json="$(mktemp)"
chmod 600 "$canary_curl_config" "$canary_root_json" "$canary_trace_json"
trap 'rm -f "$canary_curl_config" "$canary_root_json" "$canary_trace_json"' EXIT
printf 'user = "%s:%s"\n' "$LANGFUSE_PUBLIC_KEY" "$LANGFUSE_SECRET_KEY" > "$canary_curl_config"

trace_id=""
for _ in 1 2 3 4 5 6 7 8 9 10 11 12; do
  if curl --config "$canary_curl_config" --fail --silent --show-error --get \
      "${canary_host}/api/public/v2/observations" \
      --data-urlencode "name=${canary_name}" \
      --data-urlencode "fields=core,basic,io,metadata,trace_context" \
      --data-urlencode "fromStartTime=${canary_from}" \
      --data-urlencode "toStartTime=${canary_to}" \
      --data-urlencode "limit=10" > "$canary_root_json"; then
    trace_id="$(jq -r 'if (.data | length) == 1 then .data[0].traceId else empty end' \
      "$canary_root_json")"
  fi
  test -n "$trace_id" && break
  sleep 5
done
test -n "$trace_id"

canary_child="${canary_name}-child"
canary_generation="${canary_name}-generation"
verify_canary() {
  jq -e \
    --arg root "$canary_name" \
    --arg child "$canary_child" \
    --arg generation "$canary_generation" \
    --arg marker "$LANGFUSE_CANARY_MARKER" \
    --arg sha "$LANGFUSE_CANARY_COMMIT" \
    --arg release "0.3.1" '
      def row($name): .data[] | select(.name == $name);
      (row($root)) as $root_row |
      ((.data | length) == 3) and
      ((.meta.cursor // null) == null) and
      (([.data[].name] | sort) == ([$root, $child, $generation] | sort)) and
      ($root_row.type == "SPAN") and
      ($root_row.parentObservationId == null) and
      ($root_row.input == ("root-input-" + $marker)) and
      ($root_row.output == ("root-output-" + $marker)) and
      ((row($child).type == "SPAN") and
        (row($child).parentObservationId == $root_row.id) and
        (row($child).input == ("child-input-" + $marker)) and
        (row($child).output == ("child-output-" + $marker))) and
      ((row($generation).type == "GENERATION") and
        (row($generation).parentObservationId == $root_row.id) and
        (row($generation).input == ("generation-input-" + $marker)) and
        (row($generation).output == ("generation-output-" + $marker))) and
      ([.data[].userId] | all(. == ("canary-user-" + $marker))) and
      ([.data[].sessionId] | all(. == ("canary-session-" + $marker))) and
      ([.data[].version] | all(. == $sha)) and
      ([.data[].release] | all(. == $release)) and
      ([.data[].environment] | all(. == "release-canary")) and
      ([.data[].traceName] | all(. == $root)) and
      ([.data[].tags] | all((sort) == (["release-canary", $marker] | sort))) and
      ([.data[].metadata.canary_marker] | all(. == $marker))
    ' "$canary_trace_json"
}

for _ in 1 2 3 4 5 6 7 8 9 10 11 12; do
  if curl --config "$canary_curl_config" --fail --silent --show-error --get \
      "${canary_host}/api/public/v2/observations" \
      --data-urlencode "traceId=${trace_id}" \
      --data-urlencode "fields=core,basic,io,metadata,trace_context" \
      --data-urlencode "fromStartTime=${canary_from}" \
      --data-urlencode "toStartTime=${canary_to}" \
      --data-urlencode "limit=10" > "$canary_trace_json" &&
      verify_canary > /dev/null; then
    break
  fi
  sleep 5
done
verify_canary
```

Retain the `traceId` and canary marker in the release audit record. Investigate
any failed assertion before tagging.

## Sign the final tag

After approval, confirm that the clean checkout still matches the verified SHA.
Use a signing key registered with GitHub. Pushing this tag starts the upload workflow.

```bash
set -euo pipefail
git fetch origin main
test -z "$(git status --porcelain)"
test "$(git rev-parse HEAD)" = "$release_sha"
test "$(git rev-parse origin/main)" = "$release_sha"
test "$(./mvnw -q -DforceStdout help:evaluate -Dexpression=project.version)" = 0.3.1
git tag -s -m "Release 0.3.1" v0.3.1 "$release_sha"
git push origin v0.3.1
```

## What the tag workflow enforces

Before Central credentials become available, `release.yml` checks all of the following.

- A GitHub-verified signed annotated `vMAJOR.MINOR.PATCH` tag on a commit
  reachable from `main`, aligned versions and documentation, and no existing
  GitHub release or public Maven Central POM for any of the five coordinates.
- Java 17 `clean verify`, coverage, Javadocs and japicmp compatibility for
  all four JARs against `0.3.0`.
- SpotBugs for all four JARs, third-party licenses and the five SBOM scans above.
- Core on Java 11, 17 and 21. Boot 3 on Java 17 and 21 with Spring AI 1.0.9
  and LangChain4j 1.0.0, then Spring AI 1.1.8 and LangChain4j 1.18.0.
- The three framework examples, installed consumer checks including Boot 3
  and Boot 4 on Java 17, Core operational contracts and both Docker read-backs.

The `central-validation` environment is entered only after every gate succeeds. The deploy job builds and signs once, uploads a candidate named `io.github.chomingi:langfuse-otel-java:<version>`, waits for `VALIDATED`, and stops. The following job has the only `contents:write` permission and creates a draft GitHub release without checking out or building repository code.

## Require sustained load on the final SHA before publication

Dispatch [core-operations.yml](.github/workflows/core-operations.yml) against the
final tag. A run on `main` also qualifies if its head SHA matches the signed tag.
This is a separate publication gate. Central validation can finish while it runs.

```bash
gh workflow run core-operations.yml --ref v0.3.1
```

Allow ten minutes of warmup and two hours of measurement. When the job completes,
confirm success and record the matching run ID.

```bash
set -euo pipefail
release_sha="$(git rev-parse 'v0.3.1^{commit}')"
gh run list --workflow core-operations.yml --commit "$release_sha" --status success \
  --json databaseId,headSha | jq -e --arg sha "$release_sha" '.[] | select(.headSha == $sha)'
```

Review the clock checks, `load-soak.json` and `load-soak-summary.json` from
`core-sustained-load-<run-id>-<attempt>`. A shorter local trial or a successful
run on a different commit cannot qualify the final release.

## Inspect and publish the Central candidate

1. Open [Central Publisher Portal deployments](https://central.sonatype.com/publishing/deployments).
   Find `io.github.chomingi:langfuse-otel-java:0.3.1` in state `VALIDATED`.
   Record `central_deployment_id` and the successful `release_run_id`.
2. Inspect all five POMs, four JARs and their sources and Javadocs, the SBOM,
   checksums and signatures. Drop an incorrect bundle. Optionally test it via
   [Central's manual testing repository](https://central.sonatype.org/publish/publish-portal-api/#manually-testing-a-deployment-bundle).
3. Confirm the sustained-load result on the same commit and obtain publication
   approval. Set the two shell variables from the audit record and dispatch
   [publish-central.yml](.github/workflows/publish-central.yml) from `main`.
   **This step permanently publishes the existing candidate.**

```bash
gh workflow run publish-central.yml --ref main \
  -f version=0.3.1 -f deployment_id="$central_deployment_id" \
  -f release_run_id="$release_run_id" -F confirm_publish=true
```

The workflow verifies the signed tag, `main` ancestry, successful release run,
deployment ID in the upload log and sustained load on the same SHA. For 0.3.0 and
later it repeats the quality checks on that signed commit before requesting
`central-validation` approval. The separate credentialed job checks that any risk
acceptance is still valid after the approval wait. It checks the deployment name and five coordinates,
publishes a `VALIDATED` candidate once and waits up to 30 minutes for `PUBLISHED`.
A retry repeats the checks and resumes polling the same deployment. It never uploads a replacement.
The public POM check sends no Central credentials. Keep the GitHub release in draft
until publication and the public consumer checks below succeed.

The workflow uses the official [Central Publisher API](https://central.sonatype.org/publish/publish-portal-api/#publish-or-drop-the-deployment).


## Verify public resolution

Run on JDK 17 from the final checkout. Use a fresh repository and the Central-only
settings. Never install the reactor into this repository.

```bash
set -euo pipefail
release_m2="$(mktemp -d)"
public_mvn() {
  ./mvnw -B -ntp -U -s "$PWD/consumer-tests/dual-spring/central.xml" \
    -Dmaven.repo.local="$release_m2" "$@"
}
for coordinate in langfuse-otel-java:0.3.1:pom langfuse-otel-core:0.3.1 \
  langfuse-otel-spring-autoconfigure:0.3.1 langfuse-otel-spring-boot-starter:0.3.1 \
  langfuse-otel-spring-boot4-starter:0.3.1; do
  public_mvn -N org.apache.maven.plugins:maven-dependency-plugin:3.8.1:get \
    -Dtransitive=false -Dartifact="io.github.chomingi:$coordinate"
done
for consumer in boot3-dependency-consumer spring-boot-consumer \
  langchain4j-spring-boot-consumer core-prompt-consumer core-observation-consumer; do
  public_mvn -f "consumer-tests/$consumer/pom.xml" clean verify
done
PROBE_OUTPUT="$(mktemp -d)" PROBE_TAIL="$release_m2" PROBE_JDKS=17 JDK_17_HOME="$JAVA_HOME" \
  bash consumer-tests/dual-spring/matrix.sh
```

If synchronization is still in progress, retry resolution against Central and keep
the temporary repository for inspection. Never rebuild or upload another candidate.

## Publish the GitHub draft

After all five coordinates resolve publicly and consumer checks pass, review the
draft title and changelog link. Publish the reviewed draft.

```bash
gh release view v0.3.1 --json isDraft,url
gh release edit v0.3.1 --draft=false --latest
```

Move `main` to the next development version and update the framework example,
consumer-test and experiment properties. Keep `Unreleased` in the changelog. Advance
`api.compatibility.baseline` to `0.3.1` and keep japicmp enabled for all four modules.
Point the README snippets, `first-trace` and `cross-thread-trace` to the new public
version. Label any development build separately and require a local install.

## Failure and retry policy

- Never use **Re-run all jobs** to retry a Central upload. The deploy job rejects every workflow `run_attempt` after the first.
- If only draft creation failed after Central validation, use **Re-run failed jobs**. The already-successful deploy job is not run again, and draft creation is idempotent.
- If a gate or Central upload failed, inspect Central Portal first. If no deployment exists, start a new manual `workflow_dispatch` run for the same existing tag and explicitly confirm `confirm_no_existing_deployment`.
- Publish only a `VALIDATED` candidate that passed all publication checks. Investigate and drop any `FAILED` candidate. Do not create a second candidate for the same tag.
- If the candidate contents are wrong, drop it and prepare a new version and immutable tag. Do not move or replace a release tag that others may already have fetched.
