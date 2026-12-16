"""Isolated Maven repository fixtures; never touch the real user cache."""

import contextlib
import io
import os
from pathlib import Path
import runpy
import sys
import tempfile
import unittest
from unittest.mock import patch

module = runpy.run_path(str(Path(__file__).with_name("maven-cache.py")))


class MavenCacheTest(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.home = Path(work.name)
        self.repo = self.home / ".m2" / "repository"
        self.outputs = self.home / "output"
        self.scope = "starter-jdk21-sai1.1.8-lc4j1.18.0"
        env = {"HOME": str(self.home), "RUNNER_TEMP": str(self.home),
               "GITHUB_OUTPUT": str(self.outputs), "GITHUB_STEP_SUMMARY": str(self.home / "summary")}
        ctx = patch.dict(os.environ, env)
        ctx.start()
        self.addCleanup(ctx.stop)

    def artifact(self, name, sources=("central",), version="1", artifact="fixture"):
        folder = self.repo / "synthetic" / artifact / version
        folder.mkdir(parents=True, exist_ok=True)
        (folder / name).write_bytes(b"resource")
        with (folder / "_remote.repositories").open("a") as tracking:
            for source in sources:
                print(f"{name}>{source}=", file=tracking)
        return folder / name

    def phase(self, name, matched=""):
        self.outputs.write_text("")
        with patch.object(sys, "argv", ["maven-cache.py", name, self.scope, matched]):
            with contextlib.redirect_stdout(io.StringIO()) as result:
                module["main"]()
        return result.getvalue()

    def test_partial_hit_is_repaired_then_unchanged_warm_is_not_saved(self):
        self.artifact("partial-1.pom")
        self.assertIn("warm (1 restored", self.phase("restore", "older-immutable-key"))
        self.artifact("new-1.jar", artifact="new")
        self.assertIn("payload 8 bytes", self.phase("save"))
        self.assertEqual(self.outputs.read_text(), "changed=true\n")

        self.assertIn("warm (2 restored", self.phase("restore", "new-immutable-key"))
        self.assertIn("payload 0 bytes", self.phase("save"))
        self.assertEqual(self.outputs.read_text(), "changed=false\n")

    def test_save_excludes_local_shadow_snapshots_markers_and_links(self):
        self.phase("restore")
        released = self.artifact("fixture-1.pom")
        overwritten = self.artifact("fixture-1.jar", ("central", ""))
        snapshot = self.artifact("fixture-1-SNAPSHOT.jar", version="1-SNAPSHOT")
        marker = self.artifact("download.jar.lastUpdated")
        part = self.artifact("uncommitted.jar.part")
        untracked = released.parent / "untracked"
        untracked.write_bytes(b"not remotely resolved")
        link = released.parent / "link.jar"
        link.symlink_to(untracked)
        self.phase("save")
        self.assertTrue(released.exists())
        self.assertTrue(all(not f.exists() and not f.is_symlink()
                            for f in (overwritten, snapshot, marker, part, untracked, link)))
        self.assertEqual((released.parent / "_remote.repositories").read_text(),
                         "fixture-1.pom>central=\n")
        self.assertEqual(self.outputs.read_text(), "changed=true\n")

    def test_empty_or_failed_downloads_never_request_save(self):
        self.assertIn("cold (0 restored", self.phase("restore"))
        self.artifact("failed.pom.lastUpdated")
        self.assertIn("payload 0 bytes", self.phase("save"))
        self.assertEqual(self.outputs.read_text(), "changed=false\n")


if __name__ == "__main__":
    unittest.main()
