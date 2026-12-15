"""Check that only a Wrapper fetch error gets a bounded retry."""

import contextlib
import io
from pathlib import Path
import runpy
import subprocess
import unittest
from unittest.mock import patch

bootstrap = runpy.run_path(str(Path(__file__).with_name("maven-bootstrap.py")))["bootstrap"]
distribution = next(line.split("=", 1)[1] for line in
                    Path(".mvn/wrapper/maven-wrapper.properties").read_text().splitlines()
                    if line.startswith("distributionUrl="))


class MavenBootstrapTest(unittest.TestCase):
    def verify(self, results, expected, pauses):
        sleep = []
        with patch("subprocess.run", side_effect=[
            subprocess.CompletedProcess(["./mvnw", "--version"], code, stdout)
            for code, stdout in results
        ]) as run, contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(bootstrap(delay=sleep.append), expected)
        self.assertEqual(run.call_count, len(results))
        self.assertEqual(sleep, pauses)
        for call in run.call_args_list:
            self.assertEqual(call.args[0], ["./mvnw", "--version"])

    def test_transient_bootstrap_recovers(self):
        self.verify([(1, f"wget: Failed to fetch {distribution}\n"), (0, "Maven")], 0, [5])

    def test_persistent_bootstrap_fails_after_three_attempts(self):
        self.verify([(1, f"wget: Failed to fetch {distribution}\n")] * 3, 1, [5, 10])

    def test_checksum_error_is_not_retried(self):
        self.verify([(1, "Error: Failed to validate Maven distribution SHA-256")], 1, [])

    def test_other_download_is_not_retried(self):
        self.verify([(1, "wget: Failed to fetch https://example.invalid/other.zip")], 1, [])


if __name__ == "__main__":
    unittest.main()
