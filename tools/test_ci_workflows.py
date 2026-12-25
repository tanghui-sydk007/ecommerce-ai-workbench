"""Offline security and governance tests for GitHub Actions CI/CD and DevSecOps files."""

from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[1]
WORKFLOWS_DIR = ROOT / ".github" / "workflows"
DEPENDABOT = ROOT / ".github" / "dependabot.yml"
CODEOWNERS = ROOT / ".github" / "CODEOWNERS"
SECURITY_MD = ROOT / "SECURITY.md"


class CiCdWorkflowSecurityTest(unittest.TestCase):
    def _workflow_files(self) -> list[Path]:
        files = sorted(WORKFLOWS_DIR.glob("*.yml"))
        self.assertGreaterEqual(len(files), 3, "Expected ci.yml, release.yml, and security.yml workflows")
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

    def test_ci_workflow_gates_windows_smartly_and_enforces_complete_result_truth_table(self):
        ci_text = (WORKFLOWS_DIR / "ci.yml").read_text(encoding="utf-8")
        for required in (
            "name: Offline checks",
            "name: verify on ubuntu-latest",
            "name: build on windows-latest",
            "name: Workbench CI result",
            "validation/check.py",
            "-m unittest discover -s tools",
            "-m unittest discover -s ops/sandbox",
            "ops/delivery",
            "tools/dev.py verify",
            "tools/dev.py build",
            "docs/false/success/skipped/skipped|full/false/success/success/skipped|full/true/success/success/success",
        ):
            self.assertIn(required, ci_text)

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

    def test_security_workflow_covers_gitleaks_trivy_sbom_and_codeql_with_least_privilege(self):
        sec_wf = (WORKFLOWS_DIR / "security.yml").read_text(encoding="utf-8")
        top_section = sec_wf.split("\njobs:\n", 1)[0]
        self.assertNotIn(
            "security-events: write",
            top_section,
            "security-events: write must be scoped to specific jobs, not top-level permissions",
        )
        for required in (
            "gitleaks/gitleaks-action@",
            "aquasecurity/trivy-action@",
            "scan-type: fs",
            "scan-type: config",
            "format: cyclonedx",
            "sbom-cyclonedx.json",
            "category: trivy-fs",
            "category: trivy-config",
            "severity: CRITICAL",
            "exit-code: '1'",
            "github/codeql-action/init@",
            "github/codeql-action/analyze@",
            "github/codeql-action/upload-sarif@",
            "java-kotlin",
            "javascript-typescript",
            "queries: security-extended",
        ):
            self.assertIn(required, sec_wf)


if __name__ == "__main__":
    unittest.main()
