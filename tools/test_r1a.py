import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "validation"))
import r1a


class AcceptanceReportTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.xml = self.root / "backend/target/failsafe-reports/TEST-example.R1aFactsIT.xml"
        self.xml.parent.mkdir(parents=True)

    def test_injected_parameter_maps_to_one_method_and_duplicate_fails(self):
        case = '<testcase classname="example.R1aFactsIT" name="e25(CapturedOutput)"/>'
        self.xml.write_text(f"<testsuite>{case}</testsuite>", encoding="utf-8")
        self.assertEqual({"R1aFactsIT.e25": "通过"}, r1a.integration(self.root))
        self.xml.write_text(f"<testsuite>{case}{case}</testsuite>", encoding="utf-8")
        with self.assertRaises(ValueError):
            r1a.integration(self.root)

    def test_no_credit_for_missing_skipped_failed_or_partly_executed_checks(self):
        self.xml.write_text("""<testsuite>
            <testcase classname="example.R1aFactsIT" name="a()"><system-out>private</system-out></testcase>
            <testcase classname="example.R1aFactsIT" name="b"><skipped/></testcase>
            <testcase classname="example.R1aFactsIT" name="c"><error>private</error></testcase>
        </testsuite>""", encoding="utf-8")
        cases = {key: {"checks": ["R1aFactsIT." + name for name in key]} for key in ("a", "ab", "ac", "ad")}
        with patch.object(r1a, "ROOT", self.root), patch("builtins.print"):
            self.assertFalse(r1a.report(self.root, cases, r1a.integration(self.root), None, None))
        raw = (self.root / "results.json").read_text(encoding="utf-8")
        self.assertNotIn("private", raw)
        self.assertEqual({"通过": 1, "受阻": 1, "未跑": 1, "失败": 1}, json.loads(raw)["counts"])
