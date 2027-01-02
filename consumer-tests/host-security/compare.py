"""Compare the two sample hosts with and without the installed starter."""

import os
from pathlib import Path
import subprocess
import sys

from check import ROOT
from sbom_gate import check, read


def platform(components, host):
    required = {
        "org.springframework.boot:spring-boot",
        "org.springframework.boot:spring-boot-autoconfigure",
        "org.springframework.boot:spring-boot-actuator-autoconfigure",
        "org.springframework:spring-beans",
        "org.springframework:spring-web",
        "org.springframework:spring-webmvc",
        "org.apache.tomcat.embed:tomcat-embed-core",
    }
    versions = {c["group"] + ":" + c["name"]: c["version"] for c in components}
    check(required <= versions.keys(), f"Incomplete Web MVC and Actuator sample for {host}")
    major = versions["org.springframework.boot:spring-boot"].split(".")[0]
    check(host == "boot" + major, f"Unexpected Spring Boot version for {host}")
    return {name: versions[name] for name in required}


def verify_modules(components, gate, expected):
    installed = set()
    for item in components:
        if item["group"] != "io.github.chomingi":
            continue
        name = item["name"]
        check(name in expected and item["version"] == gate["version"],
              f"Unexpected module or version for {name}")
        hashes = [h["content"] for h in item["hashes"] if h["alg"] == "SHA-256"]
        check(hashes == [gate["runtime"][name]["sha256"]], f"Unexpected JAR for {name}")
        installed.add(name)
    check(installed == expected, "Host did not resolve the expected set of modules")


def audit(pom, output, gate, expected):
    env = os.environ.copy()
    if not expected:
        env["MAVEN_ARGS"] = env.get("MAVEN_ARGS", "") + " -Dwithout-langfuse=true"
    process = subprocess.run([sys.executable, "-B", str(Path(__file__).with_name("check.py")),
                              "--cached-db", str(pom), str(output)], env=env)
    check(process.returncode in (0, 1), f"Host scan failed in {output}")
    result = read(output / "result.json")
    check(process.returncode == int(bool(result["findings"])), "Host scan exit code mismatch")
    components = read(output / "bom.json")["components"]
    verify_modules(components, gate, expected)
    result["platform"] = platform(components, pom.parent.name)
    return result


def added_findings(before, after):
    check(before["application"] == after["application"], "Mismatched sample applications")
    check(before["platform"] == after["platform"], "The starter changed the host platform")
    return sorted(set(map(tuple, after["findings"])) - set(map(tuple, before["findings"])))


def main():
    os.umask(0o077)
    target = ROOT / "target"
    gate = read(target / "sbom-gate.json")
    out = target / "host-security"
    out.mkdir()
    regression = False
    for host, starter in (("boot3", "langfuse-otel-spring-boot-starter"),
                          ("boot4", "langfuse-otel-spring-boot4-starter")):
        pom = Path(__file__).resolve().parent / host / "pom.xml"
        before = audit(pom, out / (host + "-bare"), gate, set())
        after = audit(pom, out / (host + "-starter"), gate,
                      {starter, "langfuse-otel-core", "langfuse-otel-spring-autoconfigure"})
        added = added_findings(before, after)
        line = (f"{host} HIGH/CRITICAL findings — without starter {len(before['findings'])}, "
                f"with starter {len(after['findings'])}, added {len(added)}")
        print(line, flush=True)
        if os.environ.get("GITHUB_STEP_SUMMARY"):
            with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as summary:
                print(f"\n- {line}", file=summary)
        for row in added:
            print("New finding", *row)
        regression = regression or bool(added)
    return int(regression)


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, ValueError, KeyError, TypeError) as error:
        print(f"Cannot compare host reports: {error}", file=sys.stderr)
        sys.exit(2)
