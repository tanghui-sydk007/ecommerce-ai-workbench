"""Contract for the paths checked by GitHub Actions and the delivery check."""
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parent))
from ci_scope import Changes, Scope, changes, select


class ScopeTest(unittest.TestCase):
    def test_focused_checks_require_a_homogeneous_regular_diff(self):
        docs = {"README.md", "docs/子目录/交接.md", ".agents/skills/example/SKILL.md"}
        proto = {"prototype/index.html", "prototype/fit.test.cjs", "prototype/capabilities/center.js"}
        self.assertEqual(select(docs, "develop"), Scope("docs", False, False, False))
        self.assertEqual(select(proto, "develop"), Scope("prototype", False, False, True))
        for paths in (docs, proto):
            self.assertEqual(select(paths, "main"), Scope("full", True, False, paths == proto))
            self.assertEqual(select(paths, "develop", regular=False).scope, "full")
        for name in ("tools/example.md", ".agents/skills/example/agents/openai.yaml", "docs/x.py",
                     "frontend/src/App.vue", "unknown"):
            self.assertEqual(select(docs | {name}, "develop").scope, "full")
        for paths in (docs | proto, {"prototype/unknown.py"}, proto | {"backend/foo.java"}):
            self.assertEqual(select(paths, "develop"), Scope("full", False, False, True))
        self.assertEqual(select(proto | {"review/trial-cost.html"}, "develop"),
                         Scope("full", False, True, True))

    def test_browser_and_windows_are_independent(self):
        for name in ("review/trial-cost.html", "validation/trial_cost.py"):
            with self.subTest(name=name):
                self.assertEqual(select({name, "README.md"}, "develop"), Scope("full", False, True, False))
                self.assertEqual(select({name}, "main"), Scope("full", True, True, False))
                self.assertEqual(select({name, "backend/pom.xml"}, "develop"), Scope("full", True, True, False))
        for name in ("tools/test_workbench_skills.py", "backend/mvnw.cmd", "backend/mvnw",
                     "backend/.mvn/wrapper/maven-wrapper.properties", ".github/workflows/ci.yml",
                     "frontend/package.json", "frontend/package-lock.json", "backend/pom.xml"):
            with self.subTest(name=name):
                self.assertEqual(select({name}, "develop"), Scope("full", True, False, name in {
                    ".github/workflows/ci.yml", "frontend/package.json", "frontend/package-lock.json",
                }))
        self.assertEqual(select({"frontend/src/App.vue"}, "develop"), Scope("full", False, False, False))

    def test_missing_base_or_empty_diff_cannot_select_docs(self):
        for paths in (None, set()):
            self.assertEqual(select(paths, "develop", trial_present=True), Scope("full", True, True, True))
            self.assertEqual(select(paths, "develop"), Scope("full", True, False, True))

    def test_trial_runner_change_uses_the_checked_out_inputs(self):
        for path in ("tools/ci_trial.py", "tools/ci_scope.py", ".github/workflows/ci.yml"):
            with self.subTest(path=path):
                self.assertEqual(select({path}, "develop", trial_present=True),
                                 Scope("full", True, True, path != "tools/ci_trial.py"))
                self.assertEqual(select({path}, "develop", trial_present=False),
                                 Scope("full", True, False, path != "tools/ci_trial.py"))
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
            self.assertEqual(changes(base, cwd=folder), Changes({"tools/检查.md", "notes.md"}, False))
            self.assertIsNone(changes("0" * 40, cwd=folder))
            self.assertIsNone(changes("HEAD", cwd=folder))
            self.assertEqual(changes(base, base, cwd=folder), Changes(set(), True))

            def route(commit):
                env = dict(os.environ, BASE_SHA=commit, TARGET_BRANCH="develop")
                cmd = [sys.executable, "-I", "-B", str(Path(__file__).with_name("ci_scope.py"))]
                return subprocess.check_output(cmd, cwd=folder, env=env, text=True).splitlines()

            self.assertEqual(route(base), ["scope=full", "run_windows=true", "run_trial=false", "run_prototype=false"])

            before = git("rev-parse", "HEAD")
            (root / "notes.md").write_text("B")
            git("commit", "-qam", "regular edit")
            self.assertEqual(changes(before, cwd=folder), Changes({"notes.md"}, True))
            self.assertIn("scope=docs", route(before))
            after = git("rev-parse", "HEAD")
            git("rm", "-q", "notes.md")
            git("commit", "-qm", "delete documentation")
            self.assertEqual(changes(after, cwd=folder), Changes({"notes.md"}, False))
            self.assertIn("scope=full", route(after))
            self.assertIn("scope=full", route("0" * 40))
