"""Compare the packaged JARs using Spring AI's own 1.0.9 OpenAiChatAutoConfiguration."""
import argparse
import os
import subprocess
import tempfile
from pathlib import Path
from xml.etree import ElementTree

HERE = Path(__file__).resolve().parent
STARTER = "langfuse-otel-spring-boot-starter"
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--build", type=Path, default=HERE.parents[1], help="clean verify reactor directory")
parser.add_argument("--repository", type=Path, default=Path.home() / ".m2" / "repository")
args = parser.parse_args()

# Use the reactor's test dependencies with the actual packaged libraries, excluding
# all reactor classes and test classes. The app has no manual instrumentation code.
build = args.build.resolve()
reports = build / STARTER / "target" / "surefire-reports"
report = next(reports.glob("TEST-*.SpringAiUsageValidationTest.xml"), None)
if report is None:
    parser.error("Run clean verify for the default Spring AI 1.0.9 matrix first")
prop = ElementTree.parse(report).find('.//property[@name="java.class.path"]')
deps = [Path(p) for p in prop.get("value").split(os.pathsep) if p.endswith(".jar")]
deps = [p for p in deps if not p.name.startswith("langfuse-otel-")]
if not any(p.name == "spring-ai-openai-1.0.9.jar" for p in deps):
    parser.error("The Boot consumer fixture requires Spring AI 1.0.9")
version = ElementTree.parse(build / "pom.xml").findtext("{*}version")
jars = [build / mod / "target" / f"{mod}-{version}.jar" for mod in (STARTER, "langfuse-otel-spring-autoconfigure", "langfuse-otel-core")]
ai = args.repository / "org/springframework/ai"
for suffix in ("model-openai", "model-tool", "retry"):
    auto = f"spring-ai-autoconfigure-{suffix}"
    jars.append(ai / auto / "1.0.9" / f"{auto}-1.0.9.jar")
for jar in jars + deps:
    if not jar.is_file():
        parser.error(f"Missing dependency {jar}")
classpath = os.pathsep.join(map(str, jars + deps))
with tempfile.TemporaryDirectory() as folder:
    subprocess.run(["javac", "--release", "17", "-proc:none", "-cp", classpath, "-d", folder,
                    str(HERE / "BootUsageProbe.java")], check=True)
    subprocess.run(["java", "-Djava.net.preferIPv4Stack=true", "-cp", folder + os.pathsep + classpath,
                    "BootUsageProbe"], check=True)
