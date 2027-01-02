"""Inspect the resolved runtime of one Maven application, independently of release approval."""

import argparse
import json
import os
from pathlib import Path
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / ".github/scripts"))
from sbom_gate import check, inventory, maven_tree, read, scan


def assess(output):
    tree = read(output / "tree.json")
    check(tree["type"] != "pom", "Select the application module instead of its parent")
    root = (tree["groupId"] + ":" + tree["artifactId"], tree["version"])
    graph = set(maven_tree(tree))
    check(len(graph) > 1, "Empty Maven runtime dependency tree")
    components = inventory(output, root)
    check(set(components) | {root} == graph, "Maven and CycloneDX runtime inventories differ")
    return dict(application=root, packages=len(graph), findings=scan(output, graph))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("pom", type=Path, help="A trusted application module's pom.xml")
    parser.add_argument("output", type=Path, help="A new directory for the evidence")
    parser.add_argument("--cached-db", action="store_true", help="Use the existing Trivy vulnerability DB")
    args = parser.parse_args()
    os.umask(0o077)
    try:
        pom = args.pom.resolve(strict=True)
        out = args.output.resolve()
        out.mkdir(parents=True, exist_ok=False)
        subprocess.run([
            str(ROOT / "mvnw"), "-B", "-ntp", "-N", "-f", str(pom),
            "org.apache.maven.plugins:maven-dependency-plugin:3.8.1:tree",
            "-Dscope=runtime", "-DoutputType=json", f"-DoutputFile={out / 'tree.json'}",
            "org.cyclonedx:cyclonedx-maven-plugin:2.9.3:makeBom",
            "-DincludeCompileScope=true", "-DincludeRuntimeScope=true",
            "-DincludeProvidedScope=false", "-DincludeSystemScope=false", "-DincludeTestScope=false",
            "-DschemaVersion=1.6", "-DoutputName=bom", "-DoutputFormat=json",
            f"-DoutputDirectory={out}", "-Dcyclonedx.skipAttach=true",
        ], cwd=pom.parent, check=True)

        # Start Trivy in a fresh directory without inherited ignore files or filtering options.
        env = {k: v for k, v in os.environ.items() if not k.startswith("TRIVY_") or k == "TRIVY_CACHE_DIR"}
        subprocess.run([
            "trivy", "sbom", "--scanners", "vuln", "--list-all-pkgs",
            "--severity", "UNKNOWN,LOW,MEDIUM,HIGH,CRITICAL",
            "--no-progress", "--disable-telemetry", "--format", "json",
            "--output", "trivy-vulnerabilities.json",
            *(["--skip-db-update", "--skip-java-db-update", "--offline-scan"] if args.cached_db else []),
            "bom.json",
        ], cwd=out, env=env, check=True)
        result = assess(out)
        result["decision"] = "BLOCK" if result["findings"] else "PASS"
        (out / "result.json").write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")
    except (OSError, ValueError, TypeError, KeyError, subprocess.CalledProcessError) as exc:
        print(f"Host inventory check failed: {exc}", file=sys.stderr)
        return 2
    print(f"{result['decision']}  {result['application'][0]}  "
          f"{result['packages']} packages  {len(result['findings'])} HIGH/CRITICAL")
    for row in result["findings"]:
        print("  " + " ".join(row))
    return int(bool(result["findings"]))


if __name__ == "__main__":
    sys.exit(main())
