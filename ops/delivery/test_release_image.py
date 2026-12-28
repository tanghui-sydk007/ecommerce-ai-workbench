"""Exercise the pre-publication shell locally without a registry, Docker or a toolchain."""
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
from textwrap import dedent
import unittest
from xml.etree import ElementTree

ROOT = Path(__file__).resolve().parents[2]
BASH = shutil.which("bash")
if os.name == "nt" and shutil.which("git"):
    BASH = Path(shutil.which("git")).resolve().parents[1] / "bin/bash.exe"


class ReleaseImageTest(unittest.TestCase):
    def test_unit_gate_runs_before_integration_coverage_is_appended(self):
        pom = ElementTree.parse(ROOT / "backend/pom.xml")
        phases = {e.findtext("{*}id"): e.findtext("{*}phase") for e in pom.findall(".//{*}execution")}
        self.assertEqual("prepare-package", phases["jacoco-unit-check"])
        self.assertEqual("verify", phases["jacoco-integration-check"])

    @unittest.skipUnless(BASH and Path(BASH).is_file(), "Needs Bash for the Linux release steps")
    def test_verified_bytes_reach_the_image_or_stop_delivery(self):
        source = (ROOT / ".github/workflows/release.yml").read_text(encoding="utf-8")
        steps = [dedent(block) for block in re.findall(r"(?m)^        run: \|\n((?:(?:          .*)?\n)+)", source)]
        verify, package, image, _publish = steps
        # Commands outside the local gate are deliberately unavailable, including docker push.
        setup = r"""
set -euo pipefail
export EVENT_NAME=workflow_dispatch INPUT_VERSION=v1.2.3 INPUT_PUBLISH=false
export RUNNER_TEMP="$PWD" TMPDIR="$PWD" GITHUB_ENV="$PWD/env"
export REPO_OWNER_AND_NAME=Example/App COMMIT_SHA=0123456789abcdef
python() {
    case " $* " in
        *" tools/dev.py verify "*)
            echo verify >> builds
            [[ "$CASE" != failed ]] || return 1
            printf verified > "${!#}" ;;
        *" tools/dev.py build "*) echo build >> builds; return 1 ;;
    esac
}
docker() {
    case "$1" in
        buildx)
            [[ "$CASE" != build_failed ]] || return 1
            local frontend context iid
            while (($#)); do
                case "$1" in
                    --build-context)
                        case "$2" in
                            frontend-build=*) frontend="${2#frontend-build=}" ;;
                            backend-build=*) context="${2#backend-build=}" ;;
                        esac ;;
                    --iidfile) iid="$2" ;;
                esac
                shift
            done
            [[ "$frontend" == "$context" ]] || return 1
            cp "$context/src/backend/target/workbench.jar" image.jar
            if [[ "$CASE" == wrong_image ]]; then printf other > image.jar; fi
            echo local-image > "$iid" ;;
        run)
            [[ " $* " == *" --entrypoint sha256sum local-image -c - "* ]] || return 1
            sed 's|/app/workbench.jar|image.jar|' | sha256sum --check - ;;
        *) return 1 ;;
    esac
}
"""
        script = "\n".join([setup, verify, 'source "$GITHUB_ENV"',
                            'if [[ "$CASE" == wrong_attachment ]]; then printf other > dist-release/*.jar; fi',
                            package, image])
        for case in ("ok", "failed", "wrong_attachment", "build_failed", "wrong_image"):
            with self.subTest(case=case), tempfile.TemporaryDirectory() as tmp:
                result = subprocess.run([BASH, "--noprofile", "--norc"], cwd=tmp, input=script,
                                        env=dict(os.environ, CASE=case), text=True, capture_output=True)
                root = Path(tmp)
                self.assertEqual("verify", (root / "builds").read_text().strip())
                self.assertEqual(result.returncode == 0, case == "ok", result.stderr)
                self.assertEqual((root / "image.jar").exists(), case in ("ok", "wrong_image"))
                self.assertEqual("IMAGE_ID=" in (root / "env").read_text(), case == "ok")
                if case == "ok":
                    self.assertEqual(b"verified", (root / "image.jar").read_bytes())
                    self.assertEqual(b"verified", (root / "dist-release/workbench-v1.2.3.jar").read_bytes())
