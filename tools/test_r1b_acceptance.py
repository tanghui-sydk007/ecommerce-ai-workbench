import json
from pathlib import Path
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "validation"))
import r1b


class R1bAcceptanceTest(unittest.TestCase):
    def test_plan_covers_exact_62_r1a_and_r1b_cases(self):
        cases = r1b.plan(ROOT)
        self.assertEqual(len(cases), 62)
        r1a_ids = [k for k, v in cases.items() if v["phase"] == "R1A"]
        r1b_ids = [k for k, v in cases.items() if v["phase"] == "R1B"]
        self.assertEqual(len(r1a_ids), 46)
        self.assertEqual(len(r1b_ids), 16)
        self.assertIn("F08", r1b_ids)
        self.assertIn("F18", r1b_ids)
        self.assertIn("F32", r1b_ids)
        self.assertIn("F36", r1b_ids)
        for key, entry in cases.items():
            self.assertTrue(entry["checks"], f"{key} must have at least one automated check")

    def test_percentile_30_samples_p95_is_29th_sorted_value(self):
        samples = [float(i) for i in range(1, 31)]
        self.assertEqual(r1b.percentile(samples, 95), 29.0)
        self.assertEqual(r1b.percentile(samples, 50), 15.0)
        summary = r1b.summarize_samples(samples + [2500.0])
        self.assertEqual(summary["over_2000ms"], 1)
        self.assertEqual(summary["max_ms"], 2500.0)

    def test_report_separates_four_evidence_categories_and_rolls_up_states(self):
        cases = {
            "E01": {"phase": "R1A", "scenario": "s1", "requirements": ["G01"], "checks": ["c1"]},
            "F08": {"phase": "R1B", "scenario": "s2", "requirements": ["G08"], "checks": ["c2", "c3"]},
            "F12": {"phase": "R1B", "scenario": "s3", "requirements": ["I06"], "checks": ["c4"]},
        }
        observed = {"c1": "通过", "c2": "通过", "c3": "失败"}
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp)
            ok = r1b.report(out, cases, observed, "sha-demo", {"cold_handoff_passed": True})
            self.assertFalse(ok)
            data = json.loads((out / "results.json").read_text(encoding="utf-8"))
            self.assertEqual(data["counts"], {"通过": 1, "未跑": 1, "受阻": 0, "失败": 1})
            self.assertIn("未测", data["evidence_separation"]["ai_quality"])
            self.assertIn("未测", data["evidence_separation"]["channel_outcome"])
            self.assertEqual(data["phase_counts"]["R1A"]["通过"], 1)
            self.assertEqual(data["phase_counts"]["R1B"]["失败"], 1)

    def test_integration_parses_r1a_and_r1b_reports_and_rejects_duplicates(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            reports = root / "backend/target/failsafe-reports"
            reports.mkdir(parents=True)
            (reports / "TEST-io.github.aiops.workbench.R1aFactsIT.xml").write_text(
                '<testsuite>'
                '<testcase classname="io.github.aiops.workbench.R1aFactsIT" name="e01Pass"/>'
                '<testcase classname="io.github.aiops.workbench.R1aFactsIT" name="e02Skip"><skipped/></testcase>'
                '</testsuite>',
                encoding="utf-8",
            )
            (reports / "TEST-io.github.aiops.workbench.R1bAcceptanceIT.xml").write_text(
                '<testsuite>'
                '<testcase classname="io.github.aiops.workbench.R1bAcceptanceIT" name="f08Pass"/>'
                '<testcase classname="io.github.aiops.workbench.R1bAcceptanceIT" name="f09Fail"><failure/></testcase>'
                '</testsuite>',
                encoding="utf-8",
            )
            observed = r1b.integration(root)
            self.assertEqual(observed, {
                "R1aFactsIT.e01Pass": "通过",
                "R1aFactsIT.e02Skip": "受阻",
                "R1bAcceptanceIT.f08Pass": "通过",
                "R1bAcceptanceIT.f09Fail": "失败",
            })
            (reports / "TEST-io.github.aiops.workbench.R1bDupIT.xml").write_text(
                '<testsuite>'
                '<testcase classname="io.github.aiops.workbench.R1bAcceptanceIT" name="f08Pass"/>'
                '</testsuite>',
                encoding="utf-8",
            )
            with self.assertRaises(ValueError):
                r1b.integration(root)


if __name__ == "__main__":
    unittest.main()
