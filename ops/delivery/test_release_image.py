"""Exercise the pre-publication shell locally without a registry, Docker or a toolchain."""
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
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
            local artifact checksum=""
            while (($#)); do
                case "$1" in
                    --export-jar) artifact="$2" ;;
                    --export-sha256) checksum="$2" ;;
                esac
                shift
            done
            printf verified > "$artifact"
            if [[ -n "$checksum" && "$CASE" != missing_digest ]]; then
                printf '%s' "$EXPECTED_SHA256" > "$checksum"
                case "$CASE" in
                    empty_digest) : > "$checksum" ;;
                    bad_digest) printf 'z%.0s' {1..64} > "$checksum" ;;
                    extra_digest) printf '\n' >> "$checksum" ;;
                esac
            fi
            if [[ "$CASE" == handoff ]]; then printf other > "$artifact"; fi ;;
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
        expected = hashlib.sha256(b"verified").hexdigest()
        rejected_at_handoff = ("failed", "handoff", "missing_digest", "empty_digest", "bad_digest", "extra_digest")
        for case in ("ok", *rejected_at_handoff, "wrong_attachment", "build_failed", "wrong_image"):
            with self.subTest(case=case), tempfile.TemporaryDirectory() as tmp:
                env = dict(os.environ, CASE=case, EXPECTED_SHA256=expected)
                result = subprocess.run([BASH, "--noprofile", "--norc"], cwd=tmp, input=script,
                                        env=env, text=True, capture_output=True)
                root = Path(tmp)
                self.assertEqual("verify", (root / "builds").read_text().strip())
                self.assertEqual(result.returncode == 0, case == "ok", result.stderr)
                self.assertEqual((root / "image.jar").exists(), case in ("ok", "wrong_image"))
                exported = (root / "env").read_text()
                self.assertIn("SHOULD_PUBLISH=false", exported.splitlines())
                self.assertEqual("IMAGE_ID=" in exported, case == "ok")
                manifest = root / "dist-release/SHA256SUMS.txt"
                if case in rejected_at_handoff:
                    self.assertNotIn("VERIFIED_SHA256=", exported)
                    self.assertFalse(manifest.exists())
                if case == "ok":
                    self.assertIn(f"VERIFIED_SHA256={expected}", exported.splitlines())
                    self.assertEqual(manifest.read_text(), f"{expected}  workbench-v1.2.3.jar\n")
                    self.assertEqual(b"verified", (root / "image.jar").read_bytes())
                    self.assertEqual(b"verified", (root / "dist-release/workbench-v1.2.3.jar").read_bytes())

    @unittest.skipUnless(BASH and Path(BASH).is_file(), "Needs Bash for the Linux release steps")
    def test_publish_requires_a_complete_release_lookup_before_any_write(self):
        source = (ROOT / ".github/workflows/release.yml").read_text(encoding="utf-8")
        step = source.rsplit("      - name: ", 1)[1]
        self.assertIn("if: env.SHOULD_PUBLISH == 'true'", step)
        publish = dedent(step.split("        run: |\n", 1)[1])
        # Only shell doubles can reach gh or docker. Use real checksum tools and Python.
        setup = r"""
PATH="$PWD"
export GITHUB_STEP_SUMMARY="$PWD/summary"
sha256sum() { /usr/bin/sha256sum "$@"; }
tee() { /usr/bin/tee "$@"; }
python() { "$PYTHON_EXE" "$@"; }
timeout() {
    [[ "$1" == 60s ]] || return 2
    shift
    "$@"
}
gh() {
    case "$1 $2" in
        "api --paginate")
            [[ "$*" == "api --paginate --slurp repos/example/app/releases?per_page=100" ]] || return 2
            echo lookup >> calls
            /usr/bin/cat response
            if [[ -n "$ERROR" ]]; then echo "$ERROR" >&2; fi
            return "$STATUS" ;;
        "release create") echo create >> calls ;;
        *) echo unexpected >> calls; return 2 ;;
    esac
}
docker() {
    echo "$1" >> calls
    case "$1" in
        login) /usr/bin/cat >/dev/null ;;
        inspect) echo example/app@sha256:synthetic ;;
    esac
}
"""
        empty = "[[]]"
        other = '[[{"tag_name":"v1.2.30"}]]'
        existing = '[[{"tag_name":"v1.2.30"}],[{"tag_name":"v1.2.3"}]]'
        full = [{"tag_name": f"v2.0.{i}"} for i in range(100)]
        last = [{"tag_name": "v1.2.30"}]
        cases = [
            ("empty repository", empty, 0, ""),
            ("other version", other, 0, ""),
            ("Chinese suffix", '[[{"tag_name":"v1.2.3中"}]]', 0, ""),
            ("paired surrogates", r'[[{"tag_name":"v1.2.3\ud83d\ude80"}]]', 0, ""),
            ("ordinary notes", r'[[{"tag_name":"v1.2.30","body":"NaN\nInfinity"}]]', 0, ""),
            ("full page then other", json.dumps([full, last]), 0, ""),
            ("tag push", '[[{"tag_name":"v1.2.2"}],[{"tag_name":"v1.2.1"}]]', 0, ""),
            ("exact version", '[[{"tag_name":"v1.2.3"}]]', 0, "already exists"),
            ("existing on later page", existing, 0, "already exists"),
            ("existing draft", '[[{"tag_name":"v1.2.3","draft":true}]]', 0, "already exists"),
            ("no response", "", 0, "Invalid"),
            ("empty envelope", "[]", 0, "Invalid"),
            ("truncated", "[[", 0, "Invalid"),
            ("invalid UTF-8", b'[[{"tag_name":"v1.2.3\xff"}]]', 0, "Invalid"),
            ("truncated UTF-8", b'[[{"tag_name":"v1.2.3\xe4\xb8"}]]', 0, "Invalid"),
            ("NaN", '[[{"tag_name":"v1.2.30","id":NaN}]]', 0, "Invalid"),
            ("infinity", '[[{"tag_name":"v1.2.30","id":Infinity}]]', 0, "Invalid"),
            ("negative infinity", '[[{"tag_name":"v1.2.30","id":-Infinity}]]', 0, "Invalid"),
            ("error object", '[{"message":"Not Found"}]', 0, "Invalid"),
            ("missing tag", "[[{}]]", 0, "Invalid"),
            ("null tag", '[[{"tag_name":null}]]', 0, "Invalid"),
            ("blank tag", '[[{"tag_name":" "}]]', 0, "Invalid"),
            ("leading space", '[[{"tag_name":" v1.2.3"}]]', 0, "Invalid"),
            ("trailing space", '[[{"tag_name":"v1.2.3 "}]]', 0, "Invalid"),
            ("conflicting tags", '[[{"tag_name":"v1.2.3","tag_name":"v1.2.30"}]]', 0, "Invalid"),
            ("raw NUL", "[[\x00]]", 0, "Invalid"),
            ("escaped NUL in tag", r'[[{"tag_name":"v1.2.3\u0000"}]]', 0, "Invalid"),
            ("control in tag", r'[[{"tag_name":"v1.2.3\u0001"}]]', 0, "Invalid"),
            ("DEL in tag", r'[[{"tag_name":"v1.2.3\u007f"}]]', 0, "Invalid"),
            ("C1 in tag", r'[[{"tag_name":"v1.2\u009f.3"}]]', 0, "Invalid"),
            ("unpaired high surrogate", r'[[{"tag_name":"v1.2.3\ud800"}]]', 0, "Invalid"),
            ("unpaired low surrogate", r'[[{"tag_name":"v1.2.3\udcff"}]]', 0, "Invalid"),
            ("unpaired in metadata", r'[[{"tag_name":"v1.2.30","assets":[{"name":"\udcff"}]}]]', 0, "Invalid"),
            ("empty middle page", json.dumps([full, [], last]), 0, "Invalid"),
            ("empty first page", json.dumps([[], last]), 0, "Invalid"),
            ("non-string tag", '[[{"tag_name":123}]]', 0, "Invalid"),
            ("incomplete page", '[[],null]', 0, "Invalid"),
            ("timeout", "", 124, "timeout"),
            ("rate limit", "", 1, "HTTP 429"),
            ("bad credentials", "", 1, "HTTP 401"),
            ("forbidden", "", 1, "HTTP 403"),
            ("repository hidden", "", 1, "HTTP 404"),
            ("server error", "", 1, "HTTP 503"),
            ("partial success", other, 1, "connection reset"),
            ("missing token", empty, 0, "Missing release token"),
            ("wrong branch", empty, 0, "restricted to main"),
            ("changed jar", empty, 0, "FAILED"),
        ]
        digest = hashlib.sha256(b"verified").hexdigest()
        for case, body, status, error in cases:
            with self.subTest(case=case), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                dist = root / "dist-release"
                dist.mkdir()
                jar = dist / "workbench-v1.2.3.jar"
                jar.write_bytes(b"other" if case == "changed jar" else b"verified")
                (dist / "SHA256SUMS.txt").write_text(f"{digest}  {jar.name}\n", encoding="ascii", newline="\n")
                (root / "calls").touch()
                (root / "response").write_bytes(body if isinstance(body, bytes) else body.encode("utf-8"))
                env = dict(SYSTEMROOT=os.environ.get("SYSTEMROOT", ""), PYTHON_EXE=sys.executable,
                           EVENT_NAME="workflow_dispatch", REF_NAME="develop" if case == "wrong branch" else "main",
                           RELEASE_VERSION="v1.2.3", GITHUB_REPOSITORY="example/app", GH_TOKEN="synthetic",
                           IMAGE_ID="local-image", IMAGE_REPO="example/app", COMMIT_SHA="0123456789abcdef",
                           REGISTRY_ACTOR="example", VERIFIED_SHA256=digest, STATUS=str(status),
                           ERROR=error if status == 1 else "")
                if case == "missing token":
                    env.pop("GH_TOKEN")
                if case == "tag push":
                    env.update(EVENT_NAME="push", REF_NAME="v1.2.3")
                result = subprocess.run([BASH, "--noprofile", "--norc"], cwd=tmp, input=setup + publish,
                                        env=env, text=True, capture_output=True, timeout=15)
                calls = (root / "calls").read_text().splitlines()
                expected = [] if case in ("wrong branch", "missing token") else ["lookup"]
                if not error:
                    expected.extend(["tag", "tag", "login", "push", "push", "inspect", "create"])
                self.assertEqual(calls, expected, result.stderr)
                self.assertEqual((root / "summary").exists(), not error, result.stderr)
                self.assertEqual(result.returncode == 0, not error, result.stderr)
                self.assertIn(error, result.stderr + result.stdout)
