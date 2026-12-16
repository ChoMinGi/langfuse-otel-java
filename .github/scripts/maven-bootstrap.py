"""Validate a pinned Maven Wrapper ZIP on both cold downloads and cache hits."""

from datetime import datetime, timezone
from email.utils import parsedate_to_datetime
import hashlib
import http.client
import os
from pathlib import Path
import re
import shutil
import socket
import ssl
import stat
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
import zipfile

TRANSIENT_HTTP = {429, 500, 502, 503, 504}
MAX_RETRY_AFTER = 30


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


def config():
    props = dict(
        line.split("=", 1)
        for line in Path(".mvn/wrapper/maven-wrapper.properties").read_text().splitlines()
        if "=" in line and not line.lstrip().startswith("#")
    )
    url = props.get("distributionUrl", "")
    checksum = props.get("distributionSha256Sum", "")
    version = re.fullmatch(
        r"https://repo[.]maven[.]apache[.]org/maven2/org/apache/maven/apache-maven/"
        r"([0-9]+[.][0-9]+[.][0-9]+)/apache-maven-\1-bin[.]zip", url
    )
    if not version or not re.fullmatch(r"[a-fA-F0-9]{64}", checksum):
        raise ValueError("Expected an exact Maven Central release ZIP with pinned SHA-256")
    return url, checksum.lower(), f"apache-maven-{version[1]}"


def verify(archive, wanted):
    if not archive.is_file() or archive.is_symlink():
        raise ValueError("Missing or non-regular Maven Wrapper ZIP")
    with archive.open("rb") as stream:
        actual = hashlib.file_digest(stream, "sha256").hexdigest()
    if actual != wanted:
        raise ValueError("Maven Wrapper ZIP SHA-256 mismatch; refusing to run or replace it")


def retry_after(value, now=None):
    if not value:
        return None
    if value.isascii() and value.isdecimal():
        return int(value) if len(value) <= 8 else MAX_RETRY_AFTER + 1
    try:
        moment = parsedate_to_datetime(value)
        if moment.tzinfo is None:
            return None
        return max(0, (moment - (now or datetime.now(timezone.utc))).total_seconds())
    except (ValueError, TypeError, OverflowError):
        return None


def download(url, archive, checksum, open_url=None, delay=time.sleep):
    open_url = open_url or urllib.request.build_opener(NoRedirect()).open
    partial = archive.with_suffix(".part")
    for attempt in range(3):
        server_wait = None
        try:
            with open_url(url, timeout=25) as response, partial.open("wb") as stream:
                shutil.copyfileobj(response, stream)
                print(f"Maven Wrapper ZIP: HTTP {response.status}, {stream.tell()} bytes", flush=True)
            # Outside the transport exception types: integrity can never produce a retry.
            verify(partial, checksum)
            partial.replace(archive)
            return
        except urllib.error.HTTPError as exc:
            server_wait = retry_after(exc.headers.get("Retry-After"))
            print(f"Maven Wrapper ZIP attempt {attempt + 1}: HTTP {exc.code} {exc.reason}", flush=True)
            exc.close()
            if exc.code not in TRANSIENT_HTTP or attempt == 2:
                raise
        except (urllib.error.URLError, TimeoutError, ConnectionError, http.client.IncompleteRead) as exc:
            reason = getattr(exc, "reason", exc)
            print(f"Maven Wrapper ZIP attempt {attempt + 1}: {type(reason).__name__}: {reason}", flush=True)
            transient = isinstance(reason, (TimeoutError, ConnectionError, http.client.IncompleteRead))
            transient |= isinstance(reason, socket.gaierror) and reason.errno == socket.EAI_AGAIN
            if isinstance(reason, ssl.SSLError) or not transient or attempt == 2:
                raise
        finally:
            partial.unlink(missing_ok=True)
        wait = server_wait if server_wait is not None else (5, 10)[attempt]
        if wait > MAX_RETRY_AFTER:
            raise ValueError(f"Maven Wrapper Retry-After {wait:.0f}s exceeds the {MAX_RETRY_AFTER}s retry budget")
        print(f"Retrying Maven Wrapper ZIP after {wait:.1f}s", flush=True)
        delay(wait)


def wrapper_home(user_home, url, distribution):
    # Maven Wrapper 3.3.4 POSIX launcher uses the unsigned Java String hash.
    value = 0
    for char in url:
        value = (value * 31 + ord(char)) & 0xFFFFFFFF
    return user_home / "wrapper" / "dists" / distribution / f"{value:x}"


def install(archive, home, distribution, url):
    home.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=home.parent) as scratch:
        extracted = Path(scratch)
        with zipfile.ZipFile(archive) as bundle:
            for entry in bundle.infolist():
                path = Path(entry.filename)
                kind = stat.S_IFMT(entry.external_attr >> 16)
                if (not path.parts or path.is_absolute() or path.parts[0] != distribution
                        or ".." in path.parts or "\\" in entry.filename
                        or kind not in (0, stat.S_IFREG, stat.S_IFDIR)):
                    raise ValueError(f"Unexpected Maven ZIP member: {entry.filename!r}")
        subprocess.run(["unzip", "-q", str(archive), "-d", str(extracted)], check=True)
        candidate = extracted / distribution
        if not (candidate / "bin" / "mvn").is_file():
            raise ValueError("Verified Maven ZIP is missing its executable")
        (candidate / "mvnw.url").write_text(url + "\n")
        if home.exists():
            shutil.rmtree(home)
        candidate.rename(home)


def main():
    mode, cache_hit = sys.argv[1:]
    url, checksum, distribution = config()
    temp = Path(os.environ["RUNNER_TEMP"])
    archive = temp / "langfuse-maven-wrapper" / "maven.zip"
    archive.parent.mkdir(parents=True, exist_ok=True)
    if cache_hit == "true" or archive.exists() or archive.is_symlink():
        verify(archive, checksum)
        print("Maven Wrapper ZIP: warm, restored SHA-256 verified", flush=True)
    else:
        download(url, archive, checksum)
        print("Maven Wrapper ZIP: cold, downloaded SHA-256 verified", flush=True)
    if mode == "install":
        user_home = temp / "langfuse-maven-user"
        install(archive, wrapper_home(user_home, url, distribution), distribution, url)
        with open(os.environ["GITHUB_ENV"], "a") as environment:
            print(f"MAVEN_USER_HOME={user_home}", file=environment)
            print("MVNW_REPOURL=", file=environment)
    elif mode != "prime":
        raise ValueError("Expected prime or install")


if __name__ == "__main__":
    main()
