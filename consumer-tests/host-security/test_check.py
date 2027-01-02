"""Exercise the host policy without Maven or a network connection."""

import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

from check import assess
from compare import added_findings, platform, verify_modules


class HostAuditTest(unittest.TestCase):
    def setUp(self):
        temp = TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.out = Path(temp.name)
        self.tree = dict(groupId="app", artifactId="service", version="1", type="jar",
                         children=[dict(groupId="org", artifactId="lib", version="2", scope="runtime")])
        self.bom = dict(bomFormat="CycloneDX", specVersion="1.6",
                        metadata=dict(component=dict(group="app", name="service", version="1")),
                        components=[dict(group="org", name="lib", version="2")],
                        dependencies=[dict(ref="app", dependsOn=["lib"])])
        self.result = dict(Type="jar", Class="lang-pkgs", Packages=[
            dict(Name="app:service", Version="1"), dict(Name="org:lib", Version="2")])

    def evaluate(self):
        report = dict(ArtifactType="cyclonedx", SchemaVersion=2, Results=[self.result])
        for name, data in (("tree", self.tree), ("bom", self.bom), ("trivy-vulnerabilities", report)):
            (self.out / (name + ".json")).write_text(json.dumps(data), encoding="utf-8")
        return assess(self.out)["findings"]

    def test_clean_report(self):
        self.assertEqual([], self.evaluate())

    def test_all_blocking_severities_including_unfixed(self):
        self.result["Vulnerabilities"] = [
            dict(PkgName="org:lib", InstalledVersion="2", Severity=severity, VulnerabilityID=severity)
            for severity in ("MEDIUM", "HIGH", "CRITICAL")]
        self.assertEqual({"HIGH", "CRITICAL"}, {v[3] for v in self.evaluate()})

    def test_missing_package_in_scan(self):
        self.result["Packages"].pop()
        with self.assertRaisesRegex(ValueError, "Trivy package list"):
            self.evaluate()

    def test_maven_and_bom_disagree(self):
        self.bom["components"][0]["version"] = "3"
        with self.assertRaisesRegex(ValueError, "inventories differ"):
            self.evaluate()

    def test_unresolved_aggregator(self):
        self.tree["type"] = "pom"
        with self.assertRaisesRegex(ValueError, "application module"):
            self.evaluate()


class HostComparisonTest(unittest.TestCase):
    def test_existing_findings_remain_visible_and_a_new_finding_blocks(self):
        old = ["lib:a", "1", "CVE-2099-10000", "HIGH"]
        new = ["lib:b", "2", "CVE-2099-10001", "CRITICAL"]
        baseline = dict(application=["app:host", "1"], platform={}, findings=[old])
        self.assertEqual([], added_findings(baseline, baseline))
        self.assertEqual([tuple(new)], added_findings(baseline, dict(baseline, findings=[new])))
        self.assertEqual([old], baseline["findings"])

    def test_changed_version_of_a_flagged_package_is_a_new_finding(self):
        original = dict(application=["app:host", "1"], platform={}, findings=[["a:b", "1", "CVE-2099-10000", "HIGH"]])
        changed = dict(original, findings=[["a:b", "2", "CVE-2099-10000", "HIGH"]])
        self.assertTrue(added_findings(original, changed))

    def test_mismatched_apps_are_invalid(self):
        with self.assertRaisesRegex(ValueError, "Mismatched"):
            added_findings(dict(application=["a:b", "1"]), dict(application=["a:c", "1"]))

    def test_a_partial_or_changed_host_cannot_pass_with_zero_findings(self):
        with self.assertRaisesRegex(ValueError, "Incomplete"):
            platform([], "boot3")
        before = dict(application=["a:b", "1"], platform={"org.springframework:spring-web": "6"}, findings=[])
        with self.assertRaisesRegex(ValueError, "changed the host platform"):
            added_findings(before, dict(before, platform={"org.springframework:spring-web": "7"}))

    def test_candidate_identity_and_absence_from_control(self):
        gate = dict(version="1", runtime={"module": dict(sha256="abc")})
        jar = dict(group="io.github.chomingi", name="module", version="1",
                   hashes=[dict(alg="SHA-256", content="abc")])
        verify_modules([jar], gate, {"module"})
        verify_modules([], gate, set())
        for items, expected in (([jar], set()), ([], {"module"}),
                                ([dict(jar, version="2")], {"module"}),
                                ([dict(jar, hashes=[])], {"module"})):
            with self.subTest(items=items, expected=expected), self.assertRaises(ValueError):
                verify_modules(items, gate, expected)


if __name__ == "__main__":
    unittest.main()
