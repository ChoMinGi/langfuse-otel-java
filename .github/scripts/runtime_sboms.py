"""Build independent consumer runtime SBOMs after ./mvnw clean install."""

from pathlib import Path
import re
import shutil
import subprocess
from tempfile import TemporaryDirectory
import xml.etree.ElementTree as ET


NS = {"": "http://maven.apache.org/POM/4.0.0"}
MODULES = {
    "langfuse-otel-core",
    "langfuse-otel-spring-autoconfigure",
    "langfuse-otel-spring-boot-starter",
    "langfuse-otel-spring-boot4-starter",
}


def reactor():
    """Fail closed if the flat, shared-version JAR reactor changes shape."""
    parent = ET.parse("pom.xml").getroot()
    coordinates = ("groupId", "artifactId", "version")
    group, name, version = (parent.findtext(tag, namespaces=NS) for tag in coordinates)
    plugin = parent.findtext("properties/cyclonedx-maven-plugin.version", namespaces=NS)
    if not re.fullmatch(r"\d+\.\d+\.\d+", plugin or ""):
        raise SystemExit("Expected a pinned CycloneDX plugin version in pom.xml")
    if not all(re.fullmatch(r"[\w.-]+", value or "") for value in (group, name, version)):
        raise SystemExit("Expected literal Maven coordinates in pom.xml")

    modules = [(element.text or "").strip() for element in parent.findall("modules/module", NS)]
    if (
        parent.findtext("packaging", namespaces=NS) != "pom"
        or parent.findall("profiles/profile/modules/module", NS)
        or sorted(modules) != sorted(MODULES)
    ):
        raise SystemExit("Reactor module list changed. Review runtime SBOM coverage.")
    for artifact in modules:
        child = ET.parse(Path(artifact) / "pom.xml").getroot()
        inherited = tuple(child.findtext("parent/" + tag, namespaces=NS) for tag in coordinates)
        if (
            inherited != (group, name, version)
            or child.findtext("groupId", group, NS) != group
            or child.findtext("version", version, NS) != version
            or child.findtext("artifactId", namespaces=NS) != artifact
            or child.findtext("packaging", "jar", NS) != "jar"
            or child.findall(".//modules/module", NS)
        ):
            raise SystemExit(f"Unexpected JAR module coordinates or packaging for {artifact}")
    return group, version, plugin, modules


def generate(work, output, group, artifact, version, plugin):
    # A single dependency with no parent or imported BOM exposes the published
    # runtime closure without reintroducing the library's own optional dependencies.
    pom = work / f"probe-{artifact}.xml"
    pom.write_text(f"""<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>local.validation</groupId>
  <artifactId>probe-{artifact}</artifactId>
  <version>1</version>
  <dependencies>
    <dependency>
      <groupId>{group}</groupId>
      <artifactId>{artifact}</artifactId>
      <version>{version}</version>
    </dependency>
  </dependencies>
</project>
""", encoding="utf-8")
    output.mkdir(parents=True)
    subprocess.run([
        "./mvnw", "-B", "-ntp", "-f", str(pom),
        "org.apache.maven.plugins:maven-dependency-plugin:3.8.1:tree",
        "-Dscope=runtime", "-DoutputType=json", f"-DoutputFile={output / 'tree.txt'}",
        f"org.cyclonedx:cyclonedx-maven-plugin:{plugin}:makeBom",
        "-DschemaVersion=1.6", "-DoutputFormat=json", f"-DoutputDirectory={output}",
        "-DincludeCompileScope=true", "-DincludeRuntimeScope=true",
        "-DincludeProvidedScope=false", "-DincludeSystemScope=false", "-DincludeTestScope=false",
        "-DincludeBomSerialNumber=false", "-Dcyclonedx.skipAttach=true",
    ], check=True)
    for filename in ("tree.txt", "bom.json"):
        result = output / filename
        if not result.is_file() or not result.stat().st_size:
            raise SystemExit(f"Missing runtime evidence for {artifact}: {filename}")


def main():
    target = Path.cwd() / "target"
    if target.is_symlink():
        raise SystemExit("Refusing a symlinked target directory")
    target.mkdir(exist_ok=True)
    output = target / "runtime-sbom"
    # Invalidate old reports before validation and publish only a complete set.
    if output.exists():
        shutil.rmtree(output)
    group, version, plugin, modules = reactor()
    with TemporaryDirectory(dir=target, prefix=".runtime-sbom-") as directory:
        work = Path(directory)
        staged = work / "reports"
        for artifact in modules:
            generate(work, staged / artifact, group, artifact, version, plugin)
        staged.rename(output)


if __name__ == "__main__":
    main()
