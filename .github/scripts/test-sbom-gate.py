"""Offline regression tests. Approvals here apply only to invented package coordinates."""

from datetime import date
import json
from contextlib import redirect_stderr, redirect_stdout
from io import StringIO
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import sbom_gate as gate


class ReleaseDecisions(unittest.TestCase):
    today = date(2026, 12, 28)
    release = "1.0.0"
    compatibility = [("test:framework", "3", "CVE-2099-10001", "HIGH"),
                     ("test:adapter", "3", "CVE-2099-10002", "CRITICAL")]

    def setUp(self):
        self.runtime = {"example": {"sha256": "a" * 64, "packages": [("test:runtime", "1")], "findings": []}}
        pending = gate.decide(self.release, self.compatibility, self.runtime, "", self.today)
        self.review = {"digest": pending["reviewDigest"], "reviewer": "example",
                       "reference": "https://example.invalid/reviews/1",
                       "reviewed": "2026-12-27", "expires": "2026-12-29"}

    def decision(self, approval, *, findings=None, version=None):
        return gate.decide(version or self.release, self.compatibility if findings is None else findings,
                           self.runtime, approval, self.today)["decision"]

    def test_clean_without_approval(self):
        self.assertEqual(self.decision("", findings=[]), "PASS")

    def test_pending_review_is_a_failure(self):
        self.assertEqual(self.decision(""), "REVIEW_REQUIRED")

    def test_exact_review(self):
        self.assertEqual(self.decision(json.dumps(self.review)), "PASS_WITH_REVIEW")

    def test_review_cannot_override_runtime(self):
        for severity in ("HIGH", "CRITICAL"):
            with self.subTest(severity=severity):
                self.runtime["example"]["findings"] = [("test:runtime", "1", "CVE-2099-10003", severity)]
                self.assertEqual(self.decision(json.dumps(self.review)), "BLOCK_RUNTIME")

    def test_conflicting_scans_block_even_if_runtime_trivy_omits_the_finding(self):
        self.runtime["example"]["packages"].append(("test:adapter", "3"))
        self.assertEqual(self.decision(json.dumps(self.review)), "BLOCK_RUNTIME")

    def test_exact_version_matters(self):
        self.runtime["example"]["packages"].append(("test:adapter", "4"))
        self.assertEqual(self.decision(""), "REVIEW_REQUIRED")

    def test_release_or_jar_changes_invalidate_review(self):
        record = json.dumps(self.review)
        self.assertEqual(self.decision(record, version="1.0.1"), "REVIEW_REQUIRED")
        self.runtime["example"]["sha256"] = "b" * 64
        self.assertEqual(self.decision(record), "REVIEW_REQUIRED")

    def test_changed_inventory_invalidates_review(self):
        self.runtime["example"]["packages"].append(("test:extra", "1"))
        self.assertEqual(self.decision(json.dumps(self.review)), "REVIEW_REQUIRED")

    def test_review_is_bound_to_exact_package_version_cve_and_severity(self):
        for index, value in enumerate(("test:changed", "3.1", "CVE-2099-10004", "CRITICAL")):
            row = list(self.compatibility[0])
            row[index] = value
            with self.subTest(field=index):
                changed = [tuple(row), self.compatibility[1]]
                self.assertEqual(self.decision(json.dumps(self.review), findings=changed), "REVIEW_REQUIRED")
        self.assertEqual(self.decision(json.dumps(self.review), findings=self.compatibility[1:]), "REVIEW_REQUIRED")

    def test_malformed_and_expired_approvals_are_never_enough(self):
        for raw in ("{", "null", "true", "[]", "{}"):
            with self.subTest(raw=raw):
                self.assertEqual(self.decision(raw), "REVIEW_REQUIRED")
        for key, value in (("digest", "*"), ("expires", "2026-12-28"), ("expires", "bad-date"),
                           ("reviewed", "2026-12-29"), ("reference", "pending"), ("reviewer", "")):
            with self.subTest(key=key):
                self.assertEqual(self.decision(json.dumps({**self.review, key: value})), "REVIEW_REQUIRED")


class ScannerEvidence(unittest.TestCase):
    def setUp(self):
        self.packages = {("test:api", "3")}
        self.java = {"Class": "lang-pkgs", "Type": "jar", "Packages": [{"Name": "test:api", "Version": "3"}]}
        self.report = {"SchemaVersion": 2, "ArtifactType": "cyclonedx", "Results": [self.java]}
        self.vuln = {"Severity": "HIGH", "VulnerabilityID": "CVE-2099-10001",
                     "PkgName": "test:api", "InstalledVersion": "3"}

    def scan(self):
        with patch.object(gate, "read", return_value=self.report):
            return gate.scan(gate.TARGET, self.packages)

    def test_clean_java_report_can_omit_vulnerabilities(self):
        self.assertEqual(self.scan(), [])

    def test_only_high_and_critical_block(self):
        self.java["Vulnerabilities"] = [dict(self.vuln, Severity=x) for x in gate.SEVERITIES]
        self.assertEqual({row[3] for row in self.scan()}, {"HIGH", "CRITICAL"})

    def test_empty_or_truncated_results_block(self):
        for results in ([], [self.java, self.java], [dict(self.java, Packages=[])],
                        [dict(self.java, Type="npm")], [dict(self.java, Vulnerabilities=None)]):
            with self.subTest(results=results), self.assertRaises(ValueError):
                self.report["Results"] = results
                self.scan()

    def test_incomplete_or_unrelated_scan_blocks(self):
        self.packages.add(("test:other", "1"))
        with self.assertRaises(ValueError):
            self.scan()

    def test_wrong_version_unknown_or_missing_severity_blocks(self):
        for update in ({"InstalledVersion": "4"}, {"Severity": "high"}, {"Severity": ""}):
            with self.subTest(update=update), self.assertRaises(ValueError):
                self.java["Vulnerabilities"] = [{**self.vuln, **update}]
                self.scan()

    def test_tree_excludes_test_and_provided_scopes(self):
        tree = {"groupId": "test", "artifactId": "app", "version": "1"}
        for scope in ("test", "provided", "system"):
            with self.subTest(scope=scope), self.assertRaises(ValueError):
                list(gate.maven_tree({**tree, "children": [dict(tree, scope=scope)]}))


class WorkflowOutputs(unittest.TestCase):
    def run_gate(self, decision, expected_code, expected_output):
        with tempfile.TemporaryDirectory() as tmp:
            target = Path(tmp)
            output = target / "result"
            with (patch.object(gate, "TARGET", target),
                  patch.object(gate, "collect", return_value=("1", [], {})),
                  patch.object(gate, "decide", return_value=decision),
                  patch.dict(os.environ, {"GITHUB_OUTPUT": str(output), "GITHUB_STEP_SUMMARY": ""}),
                  redirect_stdout(StringIO())):
                self.assertEqual(gate.main(), expected_code)
            self.assertEqual(output.read_text() if output.exists() else "", expected_output)

    def test_only_passes_set_an_approval_window(self):
        base = {"runtime": {}, "aggregate": []}
        self.run_gate(dict(base, decision="PASS"), 0, "approval_window=clean\n")
        self.run_gate(dict(base, decision="PASS_WITH_REVIEW", review={"expires": "2026-12-29"}),
                      0, "approval_window=2026-12-29\n")
        for decision in ("REVIEW_REQUIRED", "BLOCK_RUNTIME"):
            self.run_gate(dict(base, decision=decision), 1, "")

    def test_missing_evidence_invalidates_a_stale_decision(self):
        with tempfile.TemporaryDirectory() as tmp:
            target = Path(tmp)
            report = target / "sbom-gate.json"
            report.write_text('{"decision": "PASS"}')
            with (patch.object(gate, "TARGET", target),
                  patch.object(gate, "collect", side_effect=FileNotFoundError),
                  redirect_stderr(StringIO())):
                self.assertEqual(gate.main(), 2)
                self.assertFalse(report.exists())


if __name__ == "__main__":
    unittest.main()
