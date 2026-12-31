"""Compare complete Maven, CycloneDX and Trivy inventories before applying release policy."""

from datetime import date, datetime, timezone
from hashlib import sha256
import json
import os
from pathlib import Path
import re
import sys

from runtime_sboms import reactor


TARGET = Path("target")
SEVERITIES = {"UNKNOWN", "LOW", "MEDIUM", "HIGH", "CRITICAL"}


def check(valid, reason):
    if not valid:
        raise ValueError(reason)


def read(path):
    return json.loads(path.read_text(encoding="utf-8"))


def gav(node):
    return node["group"] + ":" + node["name"], node["version"]


def maven_tree(node):
    yield node["groupId"] + ":" + node["artifactId"], node["version"]
    for child in node.get("children", []):
        check(child["scope"] in ("compile", "runtime"), "Unexpected consumer dependency scope")
        yield from maven_tree(child)


def inventory(directory, expected_root):
    bom = read(directory / "bom.json")
    check(bom["bomFormat"] == "CycloneDX" and bom["specVersion"] == "1.6"
          and bom["components"] and bom["dependencies"], f"Invalid SBOM in {directory}")
    check(gav(bom["metadata"]["component"]) == expected_root, f"Wrong SBOM root in {directory}")
    components = {gav(x): x for x in bom["components"]}
    check(len(components) == len(bom["components"]), f"Ambiguous Maven inventory in {directory}")
    return components


def scan(directory, packages):
    report = read(directory / "trivy-vulnerabilities.json")
    check(report["ArtifactType"] == "cyclonedx" and report["SchemaVersion"] == 2,
          f"Expected a CycloneDX scan in {directory}")
    result, = report["Results"]
    check(result["Type"] == "jar" and result["Class"] == "lang-pkgs",
          f"Expected one Java package inventory in {directory}")
    scanned = {(p["Name"], p["Version"]) for p in result["Packages"]}
    check(scanned == packages, f"Trivy package list differs from SBOM in {directory}")
    # With --list-all-pkgs, Trivy omits Vulnerabilities on clean Java reports.
    rows = result.get("Vulnerabilities", [])
    check(isinstance(rows, list), f"Invalid findings in {directory}")
    blocking = set()
    for v in rows:
        package = v["PkgName"], v["InstalledVersion"]
        check(package in scanned and v["Severity"] in SEVERITIES and v["VulnerabilityID"],
              f"Malformed or unmatched finding in {directory}")
        if v["Severity"] in {"HIGH", "CRITICAL"}:
            blocking.add((*package, v["VulnerabilityID"], v["Severity"]))
    return sorted(blocking)


def collect():
    group, version, _, modules = reactor()
    root = (group + ":langfuse-otel-java", version)
    aggregate = inventory(TARGET, root)
    check(all((group + ":" + name, version) in aggregate for name in modules),
          "Missing reactor module in aggregate SBOM")
    findings = scan(TARGET, set(aggregate) | {root})
    runtime = {}
    for name in modules:
        folder = TARGET / "runtime-sbom" / name
        consumer = ("local.validation:probe-" + name, "1")
        artifact = (group + ":" + name, version)
        components = inventory(folder, consumer)
        tree = read(folder / "tree.txt")
        direct, = tree["children"]
        check(next(maven_tree(tree)) == consumer and next(maven_tree(direct)) == artifact,
              f"Wrong consumer tree for {name}")
        packages = set(components) | {consumer}
        check(set(maven_tree(tree)) == packages, f"Maven and CycloneDX differ for {name}")
        jar = Path(name) / "target" / f"{name}-{version}.jar"
        digest = sha256(jar.read_bytes()).hexdigest()
        hashes = [h["content"] for h in components[artifact]["hashes"] if h["alg"] == "SHA-256"]
        check(hashes == [digest], f"Consumer did not resolve the current JAR for {name}")
        runtime[name] = {"sha256": digest, "packages": sorted(components), "findings": scan(folder, packages)}
    return version, findings, runtime


def check_approval(raw, digest, today):
    """Only a maintainer-controlled record outside the checkout can accept residual risk."""
    record = json.loads(raw)
    check(record["digest"] == digest, "Review evidence has changed")
    check(re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9-]{0,38}", record["reviewer"]), "Invalid reviewer")
    check(re.fullmatch(r"https://[^/\s]+/\S+", record["reference"]), "Missing review link")
    check(date.fromisoformat(record["reviewed"]) <= today < date.fromisoformat(record["expires"]),
          "Review has expired or is not active")
    return {k: record[k] for k in ("reviewer", "reference", "reviewed", "expires")}


def decide(version, findings, runtime, approval, today):
    # An aggregate finding on any runtime coordinate is blocking even if the
    # second scan unexpectedly disagrees. Scope labels alone cannot decide this.
    shipped = {pkg for module in runtime.values() for pkg in module["packages"]}
    overlap = [row for row in findings if row[:2] in shipped]
    runtime_blocked = bool(overlap or any(m["findings"] for m in runtime.values()))
    result = {"version": version, "runtime": runtime, "aggregate": findings,
              "runtimeOverlap": overlap, "runtimeStatus": "BLOCK" if runtime_blocked else "PASS"}
    if runtime_blocked:
        result["decision"] = "BLOCK_RUNTIME"
    elif not findings:
        result["decision"] = "PASS"
    else:
        # Bind review to the release, all four JARs, resolved runtime graphs and exact findings.
        canonical = json.dumps(result, sort_keys=True, separators=(",", ":")).encode()
        result["reviewDigest"] = sha256(canonical).hexdigest()
        result["decision"] = "REVIEW_REQUIRED"
        if approval:
            try:
                result["review"] = check_approval(approval, result["reviewDigest"], today)
                result["decision"] = "PASS_WITH_REVIEW"
            except (ValueError, TypeError, KeyError):
                result["reviewError"] = "Invalid, mismatched, future or expired approval"
    return result


def main():
    output = TARGET / "sbom-gate.json"
    output.unlink(missing_ok=True)
    try:
        result = decide(*collect(), os.getenv("SBOM_COMPATIBILITY_APPROVAL"), datetime.now(timezone.utc).date())
    except (OSError, ValueError, KeyError, TypeError) as exc:
        print(f"Invalid supply-chain evidence: {exc}", file=sys.stderr)
        return 2
    output.write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")
    lines = [f"SBOM decision **{result['decision']}**", ""]
    for name, module in result["runtime"].items():
        lines.append(f"- {name} ({len(module['packages'])} components) — {len(module['findings'])} High/Critical")
        lines.extend("  - " + " ".join(v) for v in module["findings"])
    lines.append(f"- Aggregate — {len(result['aggregate'])} High/Critical")
    lines.extend("  - " + " ".join(v) for v in result["aggregate"])
    if "reviewDigest" in result:
        lines.append(f"- Review digest `{result['reviewDigest']}`")
    if "reviewError" in result:
        lines.append("- " + result["reviewError"])
    print("\n".join(lines))
    if os.getenv("GITHUB_STEP_SUMMARY"):
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as summary:
            print("\n".join(lines), file=summary)
    if result["decision"] not in {"PASS", "PASS_WITH_REVIEW"}:
        return 1
    if os.getenv("GITHUB_OUTPUT"):
        window = "clean" if result["decision"] == "PASS" else date.fromisoformat(result["review"]["expires"]).isoformat()
        with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as outputs:
            print(f"approval_window={window}", file=outputs)
    return 0


if __name__ == "__main__":
    sys.exit(main())
