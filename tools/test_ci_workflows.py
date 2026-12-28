"""Offline security and governance tests for GitHub Actions CI/CD and DevSecOps files."""

from contextlib import nullcontext, suppress
from itertools import product
from pathlib import Path
import re
import runpy
import shutil
import subprocess
import sys
import tempfile
from textwrap import dedent
from types import SimpleNamespace
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parent))
import ci_trial

ROOT = Path(__file__).resolve().parents[1]
WORKFLOWS_DIR = ROOT / ".github" / "workflows"
DEPENDABOT = ROOT / ".github" / "dependabot.yml"
CODEOWNERS = ROOT / ".github" / "CODEOWNERS"
SECURITY_MD = ROOT / "SECURITY.md"
TRIAL_PRICE_MISMATCH = ("#planA .price", "¥2.52", "¥3.48 /项")


class TrialContext:
    offline = True

    def set_offline(self, offline):
        self.offline = offline


class TrialPage:
    def __init__(self, width):
        self.viewport_size = {"width": width, "height": 800}
        self.context = TrialContext()
        self.closed = False

    def set_viewport_size(self, viewport_size):
        self.viewport_size = viewport_size

    def close(self):
        self.closed = True

    def is_closed(self):
        return self.closed

    def evaluate(self, expression):
        if self.closed:
            raise RuntimeError("read from closed page")
        assert expression == "navigator.onLine"
        return not self.context.offline

    def goto(self, url):
        pass


# The tools suite runs without Playwright installed.
trial_api = patch.dict(sys.modules, {
    "playwright.sync_api": SimpleNamespace(Page=TrialPage, BrowserContext=TrialContext),
})


class CiCdWorkflowSecurityTest(unittest.TestCase):
    def _workflow_files(self) -> list[Path]:
        files = sorted(WORKFLOWS_DIR.glob("*.yml"))
        self.assertGreaterEqual(len(files), 4, "Expected ci.yml, release.yml, security.yml, and pr-lint.yml workflows")
        return files

    def test_all_workflow_actions_are_pinned_to_40_char_sha_and_disable_credential_persistence(self):
        for wf in self._workflow_files():
            text = wf.read_text(encoding="utf-8")
            uses_matches = re.findall(r"^\s*-?\s*uses:\s*([^\s#]+)", text, flags=re.MULTILINE)
            self.assertTrue(uses_matches, f"{wf.name} must declare at least one action")
            for ref in uses_matches:
                self.assertRegex(
                    ref,
                    r"^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+(?:/[A-Za-z0-9_.-]+)*@[0-9a-f]{40}$",
                    f"{wf.name} has unpinned action reference: {ref}",
                )

            checkout_count = len(re.findall(r"uses:\s*actions/checkout@[0-9a-f]{40}", text))
            persist_false_count = len(re.findall(r"persist-credentials:\s*false", text))
            self.assertEqual(
                checkout_count,
                persist_false_count,
                f"{wf.name}: every actions/checkout must set persist-credentials: false",
            )
            self.assertNotIn("write-all", text, f"{wf.name} must not grant write-all permissions")
            self.assertRegex(text, r"(?m)^permissions:\s*$", f"{wf.name} must declare top-level permissions")

    def test_workflows_never_interpolate_untrusted_github_expressions_inside_run_blocks(self):
        # Prevent GitHub Actions script injection: no ${{ ... }} inside `run:` shell bodies.
        for wf in self._workflow_files():
            lines = wf.read_text(encoding="utf-8").splitlines()
            in_run = False
            run_indent = 0
            for lineno, line in enumerate(lines, start=1):
                stripped = line.lstrip(" ")
                indent = len(line) - len(stripped)
                if not stripped:
                    continue
                if in_run:
                    if indent <= run_indent:
                        in_run = False
                    else:
                        self.assertNotIn(
                            "${{",
                            line,
                            f"{wf.name}:{lineno} untrusted expression interpolation inside run block",
                        )
                        continue
                if stripped.startswith("#"):
                    continue
                if re.match(r"^(?:-\s+)?run:\s*[|>]-?\s*$", stripped):
                    in_run = True
                    run_indent = indent
                    continue
                if re.match(r"^(?:-\s+)?run:\s+\S", stripped):
                    self.assertNotIn(
                        "${{",
                        stripped,
                        f"{wf.name}:{lineno} inline expression inside single-line run:",
                    )

    def test_ci_workflow_wires_selected_checks_to_result(self):
        ci_text = (WORKFLOWS_DIR / "ci.yml").read_text(encoding="utf-8")
        for required in (
            "name: Offline checks",
            "name: verify on ubuntu-latest",
            "name: build on windows-latest",
            "name: Workbench CI result",
            "validation/check.py",
            "tools/ci_scope.py",
            "if: steps.changes.outputs.run_trial == 'true'",
            "Verify trial cost in an offline browser",
            "tools/ci_trial.py --chromium",
            "-m unittest discover -s tools",
            "-m unittest discover -s ops/sandbox",
            "ops/delivery",
            "tools/dev.py verify",
            "tools/dev.py build",
            "node --test --test-reporter=junit prototype/fit.test.cjs",
            "-p test_workbench_skills.py",
            "if: steps.changes.outputs.run_prototype == 'true'",
            "if: needs.offline.outputs.scope == 'full'",
            "needs: [offline, verify-linux, build-windows]",
            "if: always()",
        ):
            self.assertIn(required, ci_text)

        _, jobs = self._split_jobs(ci_text)
        fields = ("scope", "run_windows", "run_trial", "run_prototype", "fixtures", "docs", "prototype", "trial")
        for field in fields:
            source = f"changes.outputs.{field}" if field.startswith("run_") or field == "scope" else f"{field}.outcome"
            self.assertIn(f"{field}: ${{{{ steps.{source} }}}}", jobs["offline"])
            self.assertIn(f"{field.upper()}: ${{{{ needs.offline.outputs.{field} }}}}", jobs["result"])
        for name, job in (("OFFLINE", "offline"), ("LINUX", "verify-linux"), ("WINDOWS", "build-windows")):
            self.assertIn(f"{name}: ${{{{ needs.{job}.result }}}}", jobs["result"])

    @unittest.skipUnless(shutil.which("node"), "Prototype execution requires Node")
    def test_prototype_step_requires_the_actual_cases(self):
        _, jobs = self._split_jobs((WORKFLOWS_DIR / "ci.yml").read_text(encoding="utf-8"))
        step, = (s for s in self._split_steps(jobs["offline"]) if "id: prototype\n" in s)
        install, check = dedent(step.split("run: |", 1)[1]).strip().split("\n", 1)
        self.assertIn("npm ci", install)
        bash = Path(shutil.which("git")).parents[1] / "bin/bash.exe" if sys.platform == "win32" else "bash"
        entry = Path("prototype/fit.test.cjs")
        names = re.findall(r"^test\('([^']+)'", (ROOT / entry).read_text(encoding="utf-8"), re.MULTILINE)
        self.assertGreaterEqual(len(names), 6)
        cases = [f"test('{name}', () => require('node:assert').ok(true));" for name in names]
        with tempfile.TemporaryDirectory() as directory:
            target = Path(directory) / entry
            target.parent.mkdir()
            for label, lines, expected in (
                ("completed", cases, True),
                ("comments", ["// no tests"], False),
                ("skipped", [line.replace("test(", "test.skip(") for line in cases], False),
                ("one skipped", [cases[0].replace("test(", "test.skip("), *cases[1:]], False),
                ("todo", [cases[0].replace("test(", "test.todo("), *cases[1:]], False),
                ("unrelated replacement", ["test('other', () => {});", *cases[1:]], False),
                ("failure", [cases[0].replace("ok(true)", "ok(false)"), *cases[1:]], False),
            ):
                with self.subTest(label=label):
                    header = "" if label == "comments" else "const test = require('node:test');\n"
                    target.write_text(header + "\n".join(lines), encoding="utf-8")
                    proc = subprocess.run([bash, "--noprofile", "--norc", "-eo", "pipefail", "-c", check],
                                          cwd=directory, capture_output=True)
                    self.assertEqual(proc.returncode == 0, expected, proc.stderr.decode("utf-8", "replace"))

    def test_actual_result_step_accepts_only_the_selected_successes(self):
        # Execute exactly what Actions runs, including its exit status.
        _, jobs = self._split_jobs((WORKFLOWS_DIR / "ci.yml").read_text(encoding="utf-8"))
        step, = self._split_steps(jobs["result"])
        self.assertIn("shell: python", step)
        program = compile(dedent(step.split("run: |", 1)[1]), "ci.yml/result", "exec")

        def passes(env):
            with patch("os.environ", env):
                try:
                    exec(program, {})
                except SystemExit as error:
                    return error.code in (None, 0)
                return True

        with tempfile.TemporaryDirectory() as folder:
            flags = ("RUN_WINDOWS", "RUN_TRIAL", "RUN_PROTOTYPE")
            checks = ("OFFLINE", "FIXTURES", "DOCS", "PROTOTYPE", "TRIAL", "LINUX", "WINDOWS")
            routes = [("docs", False, False, False), ("prototype", False, False, True)]
            routes.extend(("full", *bits) for bits in product((False, True), repeat=3))
            for scope, windows, trial, prototype in routes:
                env = {"SCOPE": scope, "GITHUB_STEP_SUMMARY": str(Path(folder) / "summary")}
                env.update(zip(flags, (str(b).lower() for b in (windows, trial, prototype))))
                active = (True, True, scope != "full", prototype, trial, scope == "full", windows)
                env.update(zip(checks, ("success" if b else "skipped" for b in active)))
                self.assertTrue(passes(env), env)
                for name in checks:
                    for status in ("", "success", "failure", "cancelled", "skipped"):
                        if status != env[name]:
                            self.assertFalse(passes(env | {name: status}), (env, name, status))
                for key in ("SCOPE", *flags):
                    for value in ("", "unknown", "false", "true"):
                        if value != env[key]:
                            self.assertFalse(passes(env | {key: value}), (env, key, value))
                if scope != "full":
                    self.assertFalse(passes(env | {"RUN_WINDOWS": "true", "WINDOWS": "success"}))

    @trial_api
    def test_trial_requires_both_inputs_and_both_viewports(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            for name in ci_trial.INPUTS:
                path = root / name
                with self.assertRaises(ValueError):
                    ci_trial.require_inputs(root)
                path.parent.mkdir()
                path.touch()
                with self.assertRaises(ValueError):
                    ci_trial.require_inputs(root)
                path.write_bytes(b"test")
            ci_trial.require_inputs(root)

        suite = SimpleNamespace(PAGE=None)

        def main():
            for width in widths:
                suite.check(TrialPage(width))
            if failed:
                raise RuntimeError("aborted after checks")
            if explicit_exit:
                raise SystemExit(status)
            return status

        def check(page):
            # Reapplying the same settings does not change the check conditions.
            page.set_viewport_size(page.viewport_size)
            page.context.set_offline(True)
            if suite.PAGE is None:
                if bad_page:
                    raise AssertionError("real regression")
            elif not noop:
                if unrelated:
                    raise AssertionError("another failure")
                raise AssertionError(TRIAL_PRICE_MISMATCH)

        suite.main, suite.check = main, check
        status, explicit_exit = None, False
        widths = (1280, 390)
        noop = unrelated = failed = bad_page = False
        ci_trial.verify(suite)
        self.assertIs(suite.check, check)
        self.assertIsNone(suite.PAGE)
        for explicit_exit in (False, True):
            for status in (None, 0, 23, "failed"):
                with self.subTest(status=status, explicit_exit=explicit_exit):
                    if status in (None, 0):
                        ci_trial.verify(suite)
                    else:
                        with self.assertRaisesRegex(RuntimeError, "Trial script failed"):
                            ci_trial.verify(suite)
        status, explicit_exit = 0, True
        widths = (1280, 768, 390)
        ci_trial.verify(suite)
        for widths in ((), (390,), (1280,), (1280, 1280), (768, 390)):
            with self.subTest(widths=widths), self.assertRaisesRegex(RuntimeError, "Missing trial"):
                ci_trial.verify(suite)
        widths = (1280, 390)
        noop = True
        with self.assertRaisesRegex(RuntimeError, "incorrect price"):
            ci_trial.verify(suite)
        noop = False
        unrelated = True
        with self.assertRaisesRegex(AssertionError, "another failure"):
            ci_trial.verify(suite)
        unrelated = False
        failed = True
        with self.assertRaisesRegex(RuntimeError, "aborted"):
            ci_trial.verify(suite)
        failed = False
        bad_page = True
        with self.assertRaisesRegex(AssertionError, "real regression"):
            ci_trial.verify(suite)

    @trial_api
    def test_trial_requires_stable_width_and_offline_state_during_both_checks(self):
        def main():
            for width in (1280, 390):
                suite.check(TrialPage(width))

        def check(page):
            wrong_price = suite.PAGE is not None
            if wrong_price == on_control:
                size = page.viewport_size
                if change == "width":
                    page.set_viewport_size(viewport_size={**size, "width": 1280})
                    if restore:
                        page.set_viewport_size(size)
                elif change == "online":
                    page.context.set_offline(offline=False)
                    if restore:
                        page.context.set_offline(True)
                else:
                    # The observed browser state can also drift without a setter call.
                    page.context.offline = False
            if wrong_price:
                raise AssertionError(TRIAL_PRICE_MISMATCH)

        suite = SimpleNamespace(PAGE=None, main=main, check=check)
        for on_control in (False, True):
            for change, restore in (("width", False), ("width", True), ("online", False),
                                    ("online", True), ("drift", False)):
                with self.subTest(control=on_control, change=change, restore=restore):
                    with self.assertRaisesRegex(RuntimeError, "viewport" if change == "width" else "online"):
                        ci_trial.verify(suite)
                    self.assertIs(suite.check, check)
                    self.assertIsNone(suite.PAGE)

    @trial_api
    def test_trial_caught_violations_cannot_pass(self):
        def main():
            for width in (1280, 390):
                suite.check(TrialPage(width))
            if catch_in_main:
                with suppress(RuntimeError):
                    suite.check(TrialPage(768))

        def check(page):
            if suite.PAGE is not None:
                if not catch_in_main:
                    with suppress(RuntimeError):
                        page.context.set_offline(False)
                        page.context.set_offline(True)
                elif page.viewport_size["width"] == 768:
                    page.set_viewport_size({"width": 1280, "height": 800})
                raise AssertionError(TRIAL_PRICE_MISMATCH)

        suite = SimpleNamespace(PAGE=None, main=main, check=check)
        for catch_in_main in (False, True):
            reason = "did not complete" if catch_in_main else "online"
            with self.subTest(catch_in_main=catch_in_main), self.assertRaisesRegex(RuntimeError, reason):
                ci_trial.verify(suite)

    @trial_api
    def test_trial_cli_guards_setters_saved_at_import(self):
        resize, net = TrialPage.set_viewport_size, TrialContext.set_offline
        with tempfile.TemporaryDirectory() as folder, patch.object(sys, "path", sys.path.copy()):
            root = Path(folder)
            entry = root / "tools/ci_trial.py"
            html, script = (root / name for name in ci_trial.INPUTS)
            for path in (entry, html, script):
                path.parent.mkdir()
            entry.write_bytes(Path(ci_trial.__file__).read_bytes())
            html.write_text("test", encoding="utf-8")
            script.write_text(dedent(f"""\
                import sys
                from playwright.sync_api import BrowserContext, Page
                net, resize = BrowserContext.set_offline, Page.set_viewport_size
                mode = sys.argv[1]
                if mode == "exit":
                    raise SystemExit(0)
                PAGE = None

                def check(page):
                    size = page.viewport_size
                    try:
                        if mode == "online":
                            net(page.context, False)
                        if mode == "width":
                            resize(page, dict(size, width=1280))
                        if PAGE is not None:
                            raise AssertionError({TRIAL_PRICE_MISMATCH!r})
                    finally:
                        net(page.context, True)
                        resize(page, size)

                def main():
                    page = Page(1280)
                    for width in (1280, 390):
                        net(page.context, False)
                        net(page.context, True)
                        resize(page, dict(page.viewport_size, width=width))
                        check(page)
                """), encoding="utf-8")
            for mode, error in (("outside", None), ("online", "online"), ("width", "viewport"),
                                ("exit", "exited before verification")):
                with self.subTest(mode=mode), patch.object(sys, "argv", [str(entry), mode]):
                    sys.modules.pop("trial_cost", None)
                    expected = self.assertRaisesRegex(RuntimeError, error) if error else nullcontext()
                    with expected:
                        runpy.run_path(str(entry), run_name="__main__")
                    self.assertIs(TrialPage.set_viewport_size, resize)
                    self.assertIs(TrialContext.set_offline, net)

    @trial_api
    def test_trial_setters_saved_before_check_cannot_change_either_page(self):
        def main():
            for width in (1280, 390):
                page = TrialPage(width)
                suite.resize = page.set_viewport_size
                suite.net = page.context.set_offline
                suite.check(page)

        def check(page):
            control = suite.PAGE is not None
            size = page.viewport_size
            try:
                if control == on_control:
                    if change == "width":
                        suite.resize({**size, "width": 1280})
                    else:
                        suite.net(False)
                if control:
                    raise AssertionError(TRIAL_PRICE_MISMATCH)
            finally:
                suite.resize(size)
                suite.net(True)

        suite = SimpleNamespace(PAGE=None, main=main, check=check)
        for on_control in (False, True):
            for change in ("width", "online"):
                reason = "viewport" if change == "width" else "online"
                with self.subTest(control=on_control, change=change), self.assertRaisesRegex(RuntimeError, reason):
                    ci_trial.verify(suite)

    @trial_api
    def test_trial_saved_setters_are_free_outside_check(self):
        page = TrialPage(1280)
        other = TrialPage(768)

        def main():
            suite.check(page)
            suite.resize({"width": 390, "height": 900})
            suite.net(False)
            suite.net(True)
            suite.check(page)

        def check(current):
            suite.resize = current.set_viewport_size
            suite.net = current.context.set_offline
            suite.resize({**current.viewport_size, "height": 700})
            other.set_viewport_size({"width": 768, "height": 800})
            other.context.set_offline(False)
            if suite.PAGE is not None:
                raise AssertionError(TRIAL_PRICE_MISMATCH)

        suite = SimpleNamespace(PAGE=None, main=main, check=check)
        ci_trial.verify(suite)
        suite.resize({"width": 768, "height": 800})
        self.assertEqual(page.viewport_size["width"], 768)
        self.assertFalse(other.context.offline)

    @trial_api
    def test_trial_can_close_control_after_expected_assertion(self):
        def main():
            for width in (1280, 390):
                suite.check(TrialPage(width))

        def check(page):
            if suite.PAGE is not None:
                if violate:
                    with suppress(RuntimeError):
                        page.context.set_offline(False)
                try:
                    raise AssertionError(TRIAL_PRICE_MISMATCH)
                finally:
                    page.close()

        suite = SimpleNamespace(PAGE=None, main=main, check=check)
        violate = False
        ci_trial.verify(suite)
        violate = True
        with self.assertRaisesRegex(RuntimeError, "online"):
            ci_trial.verify(suite)

    @trial_api
    def test_trial_retry_can_recover_a_timeout_but_not_a_violation(self):
        def main():
            suite.check(TrialPage(1280))
            page = TrialPage(390)
            suite.first = True
            with suppress(TimeoutError, RuntimeError, AssertionError):
                suite.check(page)
            suite.first = False
            suite.check(page)

        def check(page):
            control = suite.PAGE is not None
            if suite.first and control == on_control:
                if failure == "assertion":
                    raise AssertionError("unexpected price")
                if failure == "online":
                    with suppress(RuntimeError):
                        page.context.set_offline(False)
                        page.context.set_offline(True)
                raise TimeoutError("waiting for price")
            if control:
                raise AssertionError(TRIAL_PRICE_MISMATCH)

        for on_control in (False, True):
            for failure in ("timeout", "online", "assertion"):
                with self.subTest(control=on_control, failure=failure):
                    suite = SimpleNamespace(PAGE=None, main=main, check=check, first=False)
                    if failure == "timeout":
                        ci_trial.verify(suite)
                    else:
                        with self.assertRaises(RuntimeError):
                            ci_trial.verify(suite)

    def test_trial_control_uses_device_width(self):
        self.assertIn('<meta name="viewport" content="width=device-width', ci_trial.WRONG_PRICE)

    def test_release_workflow_is_tag_gated_dry_run_safe_and_generates_checksums(self):
        rel_text = (WORKFLOWS_DIR / "release.yml").read_text(encoding="utf-8")
        self.assertIn("v[0-9]*.[0-9]*.[0-9]*", rel_text)
        self.assertIn(r"^v[0-9]+\.[0-9]+\.[0-9]+$", rel_text)
        self.assertIn("default: false", rel_text)
        self.assertIn("SHA256SUMS.txt", rel_text)
        self.assertIn("release-manifest.json", rel_text)
        self.assertIn("docker login ghcr.io", rel_text)
        self.assertIn("gh release create", rel_text)
        self.assertIn("tools/dev.py verify", rel_text)

    def test_devsecops_files_cover_all_ecosystems_and_critical_paths(self):
        dep = DEPENDABOT.read_text(encoding="utf-8")
        for eco in ('"maven"', '"npm"', '"github-actions"', '"docker"'):
            self.assertIn(eco, dep)
        self.assertIn('target-branch: "develop"', dep)
        self.assertIn('interval: "weekly"', dep)

        owners = CODEOWNERS.read_text(encoding="utf-8")
        for path in ("/.github/", "/Dockerfile", "/backend/src/main/java/io/github/aiops/workbench/security/", "/backend/src/main/resources/db/migration/"):
            self.assertIn(path, owners)

        sec = SECURITY_MD.read_text(encoding="utf-8")
        for needle in ("fail-closed", "FORCE ROW LEVEL SECURITY", "Security Advisories", "Revert PR"):
            self.assertIn(needle, sec)

    @staticmethod
    def _split_jobs(wf_text: str) -> tuple[str, dict[str, str]]:
        top, jobs_body = wf_text.split("\njobs:\n", 1)
        matches = list(re.finditer(r"(?m)^  ([A-Za-z0-9_-]+):\s*$", jobs_body))
        jobs: dict[str, str] = {}
        for idx, match in enumerate(matches):
            start = match.start()
            end = matches[idx + 1].start() if idx + 1 < len(matches) else len(jobs_body)
            jobs[match.group(1)] = jobs_body[start:end]
        return top, jobs

    @staticmethod
    def _split_steps(job_text: str) -> list[str]:
        _, steps_body = job_text.split("\n    steps:\n", 1)
        matches = list(re.finditer(r"(?m)^      - ", steps_body))
        return [
            steps_body[m.start() : (matches[i + 1].start() if i + 1 < len(matches) else len(steps_body))]
            for i, m in enumerate(matches)
        ]

    def test_security_workflow_covers_gitleaks_trivy_sbom_and_codeql_with_least_privilege(self):
        sec_wf = (WORKFLOWS_DIR / "security.yml").read_text(encoding="utf-8")
        top_section, jobs = self._split_jobs(sec_wf)

        self.assertNotIn(": write", top_section, "Top-level security.yml permissions must be read-only")
        self.assertIn("contents: read", top_section)
        self.assertEqual(set(jobs.keys()), {"gitleaks", "trivy", "codeql"})

        gitleaks = jobs["gitleaks"]
        self.assertNotIn(": write", gitleaks, "gitleaks job must remain strictly read-only")
        self.assertIn("fetch-depth: 0", gitleaks)
        self.assertIn("gitleaks/gitleaks-action@", gitleaks)
        self.assertIn("GITLEAKS_ENABLE_COMMENTS: 'false'", gitleaks)

        trivy = jobs["trivy"]
        trivy_steps = self._split_steps(trivy)
        pkg_idx = next(
            (i for i, step in enumerate(trivy_steps) if "./mvnw -B -DskipTests package" in step),
            None,
        )
        first_trivy_idx = next(
            (i for i, step in enumerate(trivy_steps) if "aquasecurity/trivy-action@" in step),
            None,
        )
        self.assertIsNotNone(pkg_idx, "trivy job must package backend JAR before scanning Java dependencies")
        self.assertIsNotNone(first_trivy_idx)
        self.assertLess(pkg_idx, first_trivy_idx, "Backend JAR packaging must run before Trivy scans")

        trivy_action_steps = [s for s in trivy_steps if "aquasecurity/trivy-action@" in s]
        self.assertEqual(len(trivy_action_steps), 4)
        fs_sarif, cfg_sarif, sbom_step, crit_gate = trivy_action_steps
        for token in ("scan-type: fs", "scanners: vuln", "format: sarif", "severity: HIGH,CRITICAL", "limit-severities-for-sarif: true", "ignore-unfixed: true", "exit-code: '0'"):
            self.assertIn(token, fs_sarif)
        for token in ("scan-type: config", "format: sarif", "severity: HIGH,CRITICAL", "limit-severities-for-sarif: true", "exit-code: '0'", "cache: false", "skip-setup-trivy: true"):
            self.assertIn(token, cfg_sarif)
        for token in ("scan-type: fs", "format: cyclonedx", "output: sbom-cyclonedx.json", "cache: false", "skip-setup-trivy: true"):
            self.assertIn(token, sbom_step)
        for token in ("scan-type: fs", "scanners: vuln", "severity: CRITICAL", "ignore-unfixed: true", "exit-code: '1'", "cache: false", "skip-setup-trivy: true"):
            self.assertIn(token, crit_gate)
        self.assertNotIn("contents: write", trivy)
        self.assertIn("category: trivy-fs", trivy)
        self.assertIn("category: trivy-config", trivy)
        self.assertIn("actions/upload-artifact@", trivy)

        codeql = jobs["codeql"]
        self.assertNotIn("contents: write", codeql)
        for token in (
            "java-kotlin",
            "javascript-typescript",
            "build-mode: manual",
            "queries: security-extended",
            "./mvnw -B -DskipTests compile",
            'category: "/language:${{ matrix.language }}"',
            "github/codeql-action/init@",
            "github/codeql-action/analyze@",
        ):
            self.assertIn(token, codeql)

    def test_pr_lint_and_coverage_quality_gates_are_enforced_safely(self):
        for wf in self._workflow_files():
            self.assertNotIn(
                "pull_request_target",
                wf.read_text(encoding="utf-8"),
                f"{wf.name} must not use pull_request_target",
            )

        pr_lint = (WORKFLOWS_DIR / "pr-lint.yml").read_text(encoding="utf-8")
        top_section, jobs = self._split_jobs(pr_lint)
        self.assertNotIn(": write", top_section)
        self.assertEqual(set(jobs.keys()), {"conventional-title"})
        self.assertIn("permissions: {}", jobs["conventional-title"])
        self.assertNotIn("actions/checkout", pr_lint)
        self.assertIn("PR_TITLE: ${{ github.event.pull_request.title }}", pr_lint)

        ci_text = (WORKFLOWS_DIR / "ci.yml").read_text(encoding="utf-8")
        self.assertIn("tools/dev.py verify --report-dir .local/ci-coverage", ci_text)
        self.assertIn("tools/coverage_summary.py .local/ci-coverage", ci_text)
        self.assertIn("name: coverage-reports", ci_text)

        pom_text = (ROOT / "backend" / "pom.xml").read_text(encoding="utf-8")
        for token in (
            "jacoco-maven-plugin",
            "jacoco-unit-check",
            "jacoco-integration-check",
            "<minimum>0.25</minimum>",
            "<minimum>0.60</minimum>",
        ):
            self.assertIn(token, pom_text)

        vite_text = (ROOT / "frontend" / "vite.config.ts").read_text(encoding="utf-8")
        for token in ("provider: 'v8'", "json-summary", "lines: 75", "branches: 75"):
            self.assertIn(token, vite_text)

        pkg_text = (ROOT / "frontend" / "package.json").read_text(encoding="utf-8")
        self.assertIn('"test:coverage": "vitest run --coverage"', pkg_text)
        self.assertIn("npm run test:coverage", pkg_text)


if __name__ == "__main__":
    unittest.main()
