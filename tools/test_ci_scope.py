"""Contract for the paths checked by GitHub Actions and the delivery check."""
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parent))
from ci_scope import Scope, changed_paths, select


class ScopeTest(unittest.TestCase):
    def test_docs_and_unrelated_markdown(self):
        self.assertEqual(select({"README.md", "docs/子目录/交接.md"}, "main"),
                         Scope("docs", False, False))
        for name in ("tools/example.md", ".agents/skills/example/SKILL.md", "docs/x.py"):
            self.assertEqual(select({"README.md", name}, "develop").scope, "full")

    def test_browser_and_windows_are_independent(self):
        for name in ("review/trial-cost.html", "validation/trial_cost.py"):
            with self.subTest(name=name):
                self.assertEqual(select({name, "README.md"}, "develop"), Scope("full", False, True))
                self.assertEqual(select({name}, "main"), Scope("full", True, True))
                self.assertEqual(select({name, "backend/pom.xml"}, "develop"), Scope("full", True, True))
        for name in ("tools/test_workbench_skills.py", "backend/mvnw.cmd", "backend/mvnw",
                     "backend/.mvn/wrapper/maven-wrapper.properties", ".github/workflows/ci.yml",
                     "frontend/package.json", "frontend/package-lock.json", "backend/pom.xml"):
            with self.subTest(name=name):
                self.assertEqual(select({name}, "develop"), Scope("full", True, False))
        self.assertEqual(select({"frontend/src/App.vue"}, "develop"), Scope("full", False, False))

    def test_missing_base_or_empty_diff_cannot_select_docs(self):
        for paths in (None, set()):
            self.assertEqual(select(paths, "develop", trial_present=True), Scope("full", True, True))
            self.assertEqual(select(paths, "develop"), Scope("full", True, False))

    def test_trial_runner_change_uses_the_checked_out_inputs(self):
        for path in ("tools/ci_trial.py", "tools/ci_scope.py", ".github/workflows/ci.yml"):
            with self.subTest(path=path):
                self.assertEqual(select({path}, "develop", trial_present=True), Scope("full", True, True))
                self.assertEqual(select({path}, "develop", trial_present=False), Scope("full", True, False))
        self.assertFalse(select({"tools/dev.py"}, "develop", trial_present=True).run_trial)
        self.assertTrue(select({"validation/trial_cost.py"}, "develop", trial_present=False).run_trial)

    def test_read_actual_trees_including_deleted_paths_and_renames(self):
        with tempfile.TemporaryDirectory() as folder:
            def git(*args):
                return subprocess.check_output(["git", "-c", "user.name=Test",
                    "-c", "user.email=test@example.invalid", "-c", "commit.gpgsign=false", *args],
                    cwd=folder, text=True).strip()
            git("init", "-q")
            root = Path(folder)
            (root / "tools").mkdir()
            (root / "tools" / "检查.md").write_text("A")
            git("add", ".")
            git("commit", "-qm", "base")
            base = git("rev-parse", "HEAD")
            git("mv", "tools/检查.md", "notes.md")
            git("commit", "-qm", "moved")
            self.assertEqual(changed_paths(base, cwd=folder), {"tools/检查.md", "notes.md"})
            self.assertIsNone(changed_paths("0" * 40, cwd=folder))
            self.assertIsNone(changed_paths("HEAD", cwd=folder))
            self.assertEqual(changed_paths(base, base, cwd=folder), set())
            env = dict(os.environ, BASE_SHA=base, TARGET_BRANCH="develop")
            output = subprocess.check_output([sys.executable, "-I", "-B", str(Path(__file__).with_name("ci_scope.py"))],
                                             cwd=folder, env=env, text=True)
            self.assertEqual(output.splitlines(), ["scope=full", "run_windows=true", "run_trial=false"])
