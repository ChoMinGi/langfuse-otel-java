# Check a Maven application's runtime dependencies

Run this optional check from the repository root with Python 3, a JDK suitable for
your project and Trivy on `PATH`. Select a trusted application module. Install any
sibling modules first and select the same Maven profiles you use in production.

```sh
audit=consumer-tests/host-security
python3 -B "$audit/check.py" /path/to/application/pom.xml target/host-check
```

Choose a new output directory each time. Maven resolves the compile and runtime
graph and generates a CycloneDX SBOM. The script compares both inventories with
the complete set of packages scanned by Trivy. The result covers Maven runtime
dependencies. Check your container image, provided libraries and any extra JARs
copied into the distribution separately.

| Exit | Meaning |
| --- | --- |
| 0 | Matching inventories and no HIGH or CRITICAL findings |
| 1 | At least one HIGH or CRITICAL finding, including unfixed issues |
| 2 | The check failed or the evidence was incomplete |

Keep `tree.json`, `bom.json`, `trivy-vulnerabilities.json` and `result.json` private
if they identify internal packages. Library release approvals have no effect here.
The scanner runs in the fresh output directory with only `TRIVY_CACHE_DIR` inherited
among Trivy-specific variables. Use `--cached-db` to repeat a comparison with a
previously downloaded database. Maven still resolves dependencies normally.

## How CI checks for regressions

After the [five library scans](../../RELEASING.md#review-the-five-dependency-scans),
run `python3 -B consumer-tests/host-security/compare.py` with the same
`TRIVY_CACHE_DIR`. The command requires a fresh `target/host-security` path.
It checks the starter, Core and shared module versions and SHA-256 hashes against
`target/sbom-gate.json`. The control must contain none of those modules.
Both runs must use the expected Boot major version, with matching Boot,
Actuator auto-configuration, Beans, Web, MVC and Tomcat Core versions.

Each application scan returns 1 on **any** High or Critical finding. CI compares
the two sets for each Boot line by package, version, advisory ID and severity.
It rejects added findings even if the total count stays the same. It also fails
if a scan is incomplete or the candidate JARs differ. A successful comparison
can still have a blocked application. Check the individual `result.json` files
under `target/host-security` for that decision.

## Reproduce the Web MVC and Actuator comparison

Install the four candidate JARs locally with `./mvnw clean install`. The two sample
POMs model application dependencies. They run no server. The Boot 3 examples
below are expected to exit with status 1 on the database used for this comparison.

```sh
audit=consumer-tests/host-security
python3 -B "$audit/test_check.py"
python3 -B "$audit/check.py" "$audit/boot4/pom.xml" target/check-boot4
python3 -B "$audit/check.py" --cached-db "$audit/boot3/pom.xml" target/check-boot3
MAVEN_ARGS="-Dtomcat.version=10.1.59" python3 -B "$audit/check.py" --cached-db \
  "$audit/boot3/pom.xml" target/check-boot3-previous
```

For the control, add `-Dwithout-langfuse=true` to `MAVEN_ARGS` and change the output
directory. The 2026-12-29 comparison used Java 17, Trivy 0.72.0, its 01:15 UTC
database and the 0.3.1 starters. Each column counts HIGH and CRITICAL
package findings. A CVE affecting two packages counts twice.

| Boot | Framework | Embedded Tomcat | Without starter | With matching starter |
| --- | --- | --- | ---: | ---: |
| 3.5.16 | 6.2.19 | 10.1.59 | 8 | 8 |
| 3.5.16 | 6.2.19 | 10.1.63 | 7 | 7 |
| 4.2.1 | 7.1.1 | 11.0.30 | 0 | 0 |

Each pair had identical affected packages, versions, advisory IDs and severities.
Upgrading the Boot 3 application's Tomcat line removed the
[Tomcat finding](https://tomcat.apache.org/security-10.html). The Spring findings
remain. Spring lists [Boot 3.5.18](https://spring.io/security/cve-2026-59414/)
and [Framework 6.2.20](https://spring.io/security/cve-2026-59282/) as enterprise
fixes for these lines. The licensed combination was unavailable for this run.
Use an aligned, patched platform and repeat the check against your own module.
Moving to Boot 4 also requires the matching Boot 4 starter and application
compatibility testing.
