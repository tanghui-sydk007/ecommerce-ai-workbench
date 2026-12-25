"""Unit tests for tools/coverage_summary.py and dev.export_coverage_reports."""

import io
import json
import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

TOOLS_DIR = Path(__file__).resolve().parent
if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))

import coverage_summary
import dev


class CoverageSummaryTest(unittest.TestCase):
    def _seed_reports(self, root: Path) -> None:
        jacoco_dir = root / "backend-jacoco"
        jacoco_dir.mkdir(parents=True)
        (jacoco_dir / "jacoco.xml").write_text(
            """<?xml version="1.0" encoding="UTF-8"?>
<report name="workbench">
  <counter type="INSTRUCTION" missed="300" covered="700"/>
  <counter type="BRANCH" missed="40" covered="60"/>
  <counter type="LINE" missed="200" covered="800"/>
  <counter type="METHOD" missed="10" covered="90"/>
</report>
""",
            encoding="utf-8",
        )
        vitest_dir = root / "frontend-coverage"
        vitest_dir.mkdir(parents=True)
        (vitest_dir / "coverage-summary.json").write_text(
            json.dumps(
                {
                    "total": {
                        "lines": {"total": 200, "covered": 172, "pct": 86.0},
                        "statements": {"total": 250, "covered": 210, "pct": 84.0},
                        "branches": {"total": 100, "covered": 83, "pct": 83.0},
                        "functions": {"total": 50, "covered": 41, "pct": 82.0},
                    }
                }
            ),
            encoding="utf-8",
        )

    def test_renders_markdown_and_appends_to_github_step_summary(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            self._seed_reports(tmp_path)
            summary_file = tmp_path / "step-summary.md"
            stdout = io.StringIO()
            with patch.dict(os.environ, {"GITHUB_STEP_SUMMARY": str(summary_file)}, clear=False):
                with patch("sys.stdout", stdout):
                    rc = coverage_summary.main([str(tmp_path)])
            self.assertEqual(rc, 0)
            output = stdout.getvalue()
            self.assertIn("Backend (JaCoCo) | Lines | 800 / 1000 | **80.00%**", output)
            self.assertIn("Backend (JaCoCo) | Instructions | 700 / 1000 | **70.00%**", output)
            self.assertIn("Frontend (Vitest v8) | Lines | 172 / 200 | **86.00%**", output)
            self.assertIn("Frontend (Vitest v8) | Functions | 41 / 50 | **82.00%**", output)
            self.assertIn("## Test Coverage Summary", summary_file.read_text(encoding="utf-8"))

    def test_missing_report_raises_file_not_found(self):
        with tempfile.TemporaryDirectory() as tmp:
            with self.assertRaises(FileNotFoundError):
                coverage_summary.render_markdown(Path(tmp))

    def test_export_coverage_reports_copies_both_trees_cleanly(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            build_root = tmp_path / "build"
            report_dir = tmp_path / "out"
            (build_root / "backend/target/site/jacoco").mkdir(parents=True)
            (build_root / "backend/target/site/jacoco/jacoco.xml").write_text("<report/>", encoding="utf-8")
            (build_root / "frontend/coverage").mkdir(parents=True)
            (build_root / "frontend/coverage/coverage-summary.json").write_text("{}", encoding="utf-8")

            dev.export_coverage_reports(build_root, report_dir)
            self.assertTrue((report_dir / "backend-jacoco/jacoco.xml").is_file())
            self.assertTrue((report_dir / "frontend-coverage/coverage-summary.json").is_file())


if __name__ == "__main__":
    unittest.main()
