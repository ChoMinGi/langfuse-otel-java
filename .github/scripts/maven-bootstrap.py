"""Retry the pinned Maven Wrapper download, not Maven builds or tests."""

from pathlib import Path
import re
import subprocess
import time


def bootstrap(wrapper="./mvnw", delay=time.sleep):
    properties = dict(
        line.split("=", 1)
        for line in Path(".mvn/wrapper/maven-wrapper.properties").read_text().splitlines()
        if "=" in line and not line.lstrip().startswith("#")
    )
    url = properties.get("distributionUrl", "")
    checksum = properties.get("distributionSha256Sum", "")
    if not re.fullmatch(r"https://repo[.]maven[.]apache[.]org/maven2/org/apache/maven/apache-maven/[^/]+/[^/]+[.]zip", url):
        raise SystemExit("Expected a pinned Maven Central distribution URL")
    if not re.fullmatch(r"[0-9a-fA-F]{64}", checksum):
        raise SystemExit("Maven wrapper distribution SHA-256 is required")
    for attempt in range(3):
        result = subprocess.run([wrapper, "--version"], stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                text=True, check=False, timeout=60)
        print(result.stdout, end="", flush=True)
        if result.returncode == 0:
            return 0
        message = f"wget: Failed to fetch {url}"
        failed_download = message in result.stdout.splitlines()
        if not failed_download or attempt == 2:
            return result.returncode
        seconds = (5, 10)[attempt]
        print(f"Maven Wrapper distribution download failed; retrying only bootstrap in {seconds}s", flush=True)
        delay(seconds)


if __name__ == "__main__":
    raise SystemExit(bootstrap())
