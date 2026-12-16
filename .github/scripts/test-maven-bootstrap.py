"""A failed transport may retry, but identity/integrity failures never do."""

import hashlib
from datetime import datetime, timezone
from email.message import Message
import io
from pathlib import Path
import runpy
import tempfile
import unittest
from unittest.mock import Mock
from urllib.error import HTTPError

module = runpy.run_path(str(Path(__file__).with_name("maven-bootstrap.py")))
URL, _, DIST = module["config"]()
DATA = b"synthetic distribution"
SHA = hashlib.sha256(DATA).hexdigest()


def http_error(code, after=None):
    headers = Message()
    if after is not None:
        headers["Retry-After"] = after
    return HTTPError(URL, code, "fixture", headers, io.BytesIO())


def body(contents=DATA):
    response = io.BytesIO(contents)
    response.status = 200
    return response


class MavenBootstrapTest(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.zip = Path(work.name) / "maven.zip"
        self.waits = []

    def fetch(self, inputs):
        opener = Mock(side_effect=inputs)
        module["download"](URL, self.zip, SHA, opener, self.waits.append)
        return opener

    def test_retry_after_and_fallback(self):
        open_url = self.fetch([http_error(429, "7"), http_error(503), body()])
        self.assertEqual(self.waits, [7, 10])
        self.assertEqual(self.zip.read_bytes(), DATA)
        self.assertEqual(open_url.call_count, 3)

    def test_http_date(self):
        now = datetime(2026, 12, 15, tzinfo=timezone.utc)
        self.assertEqual(module["retry_after"]("Tue, 15 Dec 2026 00:00:12 GMT", now), 12)

    def test_persistent_limit_stops_after_two_pauses(self):
        with self.assertRaises(HTTPError):
            self.fetch([http_error(429, "1") for _ in range(3)])
        self.assertEqual(self.waits, [1, 1])
        self.assertFalse(self.zip.exists())

    def test_permanent_status_and_over_budget_are_not_retried(self):
        for result in (http_error(404), http_error(403), http_error(302), http_error(429, "120")):
            with self.assertRaises((HTTPError, ValueError)):
                self.fetch([result])
        self.assertEqual(self.waits, [])

    def test_cold_and_restored_checksum_mismatch_fail_closed(self):
        with self.assertRaisesRegex(ValueError, "SHA-256 mismatch"):
            self.fetch([body(b"corrupted")])
        self.assertFalse(self.zip.exists())
        self.zip.write_bytes(b"bad cache")
        with self.assertRaisesRegex(ValueError, "SHA-256 mismatch"):
            module["verify"](self.zip, SHA)
        self.assertEqual(self.waits, [])

    def test_wrapper_path_matches_pinned_posix_launcher(self):
        # Compare against the launcher function, not a duplicated expected constant.
        import subprocess
        script = Path("mvnw").read_text().split("hash_string() {", 1)[1].split("\n}", 1)[0]
        native = subprocess.check_output(["sh", "-c", "hash_string() {" + script
                                          + '\n}; hash_string "$1"', "fixture", URL], text=True)
        self.assertEqual(module["wrapper_home"](Path("/tmp"), URL, DIST).name, native.strip())


if __name__ == "__main__":
    unittest.main()
