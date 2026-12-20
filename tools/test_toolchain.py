from contextlib import redirect_stdout
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

import toolchain


class WorkspaceTest(unittest.TestCase):
    def setUp(self):
        self.root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.enterContext(patch.object(toolchain, "ROOT", self.root))
        self.local = self.root / ".local/dev"
        self.local.mkdir(parents=True)

    def test_only_tool_settings_reach_subprocesses(self):
        allowed = {
            "PATH": "tools", "HOME": "home", "SYSTEMROOT": "system", "JAVA_HOME": "jdk",
            "https_proxy": "proxy", "NODE_EXTRA_CA_CERTS": "ca", "DOCKER_CONTEXT": "local",
            "MAVEN_USER_HOME": "maven", "npm_config_cache": "cache", "CI": "true",
        }
        denied = dict.fromkeys((
            "DEEPSEEK_API_KEY", "OPENAI_API_KEY", "AWS_SECRET_ACCESS_KEY", "CI_JOB_TOKEN", "NPM_TOKEN",
            "WORKBENCH_DB_PASSWORD", "SPRING_DATASOURCE_PASSWORD", "SERVER_PORT", "VITE_SECRET",
            "COMPOSE_FILE", "NODE_OPTIONS", "JAVA_TOOL_OPTIONS", "MAVEN_ARGS", "UNRELATED",
        ), "synthetic")
        with patch.object(os, "environ", allowed | denied):
            self.assertEqual(toolchain.environment(), allowed)

    def test_local_java_overrides_host_java(self):
        home = self.root / "local jdk"
        binary = home / "bin" / ("java.exe" if os.name == "nt" else "java")
        binary.parent.mkdir(parents=True)
        binary.touch()
        (self.local / "java-home").write_text(str(home), encoding="utf-8-sig")
        with patch.object(os, "environ", {"PATH": "tools", "JAVA_HOME": "other"}):
            env = toolchain.environment()
        self.assertEqual(env["JAVA_HOME"], str(home))
        self.assertEqual(env["PATH"], str(home / "bin") + os.pathsep + "tools")
        self.assertEqual(toolchain.java(env), str(binary))

    def test_commands_for_a_separate_build_directory(self):
        other = self.root / "copy"
        wrapper = other / "backend/mvnw.cmd"
        wrapper.parent.mkdir(parents=True)
        wrapper.touch()
        settings = self.root / "settings.xml"
        settings.touch()
        (self.local / "maven-settings").write_text(str(settings), encoding="utf-8")
        flags = ["--global-settings", str(settings), "-B", "-ntp"]
        with patch.object(toolchain, "WINDOWS", True):
            self.assertEqual(toolchain.npm(), "npm.cmd")
            command = toolchain.maven({}, other)
            executable = Path(command[0])
            self.assertTrue(executable.is_absolute())
            self.assertTrue(executable.samefile(wrapper))
            self.assertEqual(command[1:], flags)
        with patch.object(toolchain, "WINDOWS", False):
            self.assertEqual(toolchain.npm(), "npm")
            self.assertEqual(toolchain.maven({}, other), ["sh", "./mvnw", *flags])

    def test_invalid_local_paths_are_rejected(self):
        for value in ("relative", str(self.root / "missing")):
            (self.local / "java-home").write_text(value, encoding="utf-8")
            (self.local / "maven-settings").write_text(value, encoding="utf-8")
            with patch.object(os, "environ", {}), self.assertRaises(ValueError):
                toolchain.environment()
            with self.assertRaises(ValueError):
                toolchain.maven({}, self.root)

    def test_install_reuses_success_only_until_a_manifest_changes(self):
        frontend = self.root / "frontend"
        frontend.mkdir()
        manifests = [frontend / name for name in ("package.json", "package-lock.json")]
        for path in manifests:
            path.write_text("{}", encoding="utf-8")
        env = {"PATH": "tools"}

        def install(clean=False):
            toolchain.install(env, self.root, clean=clean)

        with patch.object(subprocess, "run") as run, redirect_stdout(None):
            run.side_effect = lambda *a, **kw: (kw["cwd"] / "node_modules").mkdir(exist_ok=True)
            install()
            install()
            run.assert_called_once_with([toolchain.npm(), "ci"], cwd=frontend, env=env, check=True)
            for count, path in enumerate(manifests, 2):
                path.write_text('{"version":"1.0.0"}', encoding="utf-8")
                install()
                self.assertEqual(run.call_count, count)
            install(clean=True)
            self.assertEqual(run.call_count, 4)
            run.side_effect = subprocess.CalledProcessError(1, "npm")
            with self.assertRaises(subprocess.CalledProcessError):
                install(clean=True)
            run.side_effect = None
            install()
            self.assertEqual(run.call_count, 6)


class CheckTest(unittest.TestCase):
    def setUp(self):
        self.enterContext(patch.object(toolchain, "WINDOWS", False))
        self.enterContext(patch.object(sys, "platform", "linux"))
        self.unzip = self.enterContext(patch("shutil.which", return_value="/bin/unzip"))
        self.versions = {
            "java": "openjdk 21.0.5 2024-10-15", "javac": "javac 21.0.5", "node": "v24.15.0",
            "npm": "11.0.0", "compose": "v2.17.0-desktop.1", "docker": "27.1.1",
        }
        self.seen = set()
        self.enterContext(patch.object(subprocess, "run", side_effect=self.run_command))

    def run_command(self, args, **kwargs):
        tool = "compose" if args[:2] == ["docker", "compose"] else args[0]
        self.seen.add(tool)
        self.assertEqual(kwargs["env"], {})
        self.assertTrue(kwargs["check"])
        if tool not in self.versions:
            raise FileNotFoundError(tool)
        return subprocess.CompletedProcess(args, 0, stdout=self.versions[tool])

    def test_requirements_and_engine_declarations(self):
        frontend = Path(__file__).resolve().parents[1] / "frontend"
        package = json.loads((frontend / "package.json").read_text(encoding="utf-8"))
        lock = json.loads((frontend / "package-lock.json").read_text(encoding="utf-8"))
        self.assertEqual(package["engines"], {"node": "^24.15.0"})
        self.assertEqual(lock["packages"][""]["engines"], package["engines"])
        toolchain.check({}, docker=True)
        self.assertEqual(self.seen, set(self.versions))

    def test_rejects_old_or_incompatible_tools(self):
        with patch.object(sys, "version_info", (3, 11)), self.assertRaises(RuntimeError):
            toolchain.check({}, docker=False)
        for name, value in (("java", "openjdk 17"), ("javac", "javac 22"), ("node", "v24.14.9"),
                            ("node", "v25.0.0"), ("compose", "2.16.9"), ("compose", "unknown")):
            with self.subTest(name=name, value=value), patch.dict(self.versions, {name: value}):
                with self.assertRaises(RuntimeError):
                    toolchain.check({}, docker=True)
        del self.versions["npm"]
        with self.assertRaises(RuntimeError):
            toolchain.check({}, docker=False)

    def test_tool_errors_and_timeouts_are_reported(self):
        for error in (subprocess.CalledProcessError(1, "java"), subprocess.TimeoutExpired("java", 10)):
            with patch.object(subprocess, "run", side_effect=error), self.assertRaises(RuntimeError):
                toolchain.check({}, docker=False)

    def test_runtime_and_build_check_different_requirements(self):
        self.unzip.return_value = None
        toolchain.check({}, docker=False, runtime_only=True)
        self.assertEqual(self.seen, {"java"})
        with self.assertRaises(RuntimeError):
            toolchain.check({}, docker=False)
        self.assertNotIn("docker", self.seen)
        self.versions["compose"] = "5.0.0"
        toolchain.check({}, docker=True, runtime_only=True)
        del self.versions["docker"]
        with self.assertRaises(RuntimeError):
            toolchain.check({}, docker=True, runtime_only=True)

    def test_windows_does_not_require_unzip(self):
        self.unzip.return_value = None
        self.versions = {"java.exe": "java 21", "javac.exe": "javac 21", "npm.cmd": "11", "node": "v24.20.0"}
        with patch.object(sys, "platform", "win32"), patch.object(toolchain, "WINDOWS", True):
            toolchain.check({}, docker=False)
        self.assertEqual(self.seen, set(self.versions))
