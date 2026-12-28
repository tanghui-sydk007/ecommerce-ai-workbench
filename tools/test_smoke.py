from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import call, patch
from zipfile import ZipFile

import smoke


class JarSmokeTest(unittest.TestCase):
    def setUp(self):
        self.jar = Path(self.enterContext(tempfile.TemporaryDirectory())) / "app.jar"
        with ZipFile(self.jar, "w") as jar:
            for name in smoke.check_release.CONFIG:
                jar.write(smoke.ROOT / smoke.RESOURCES / name, "BOOT-INF/classes/" + name)
        # This lightweight HTTP fixture has the real configuration but no Boot classes.
        self.contents = self.enterContext(patch.object(smoke.check_release, "verify_contents"))
        self.enterContext(patch("builtins.print"))
        self.launch = self.enterContext(patch("smoke.subprocess.Popen"))
        self.process = self.launch.return_value
        self.process.poll.return_value = None
        self.http = self.enterContext(patch("smoke.HTTPConnection"))
        self.http.return_value.request.side_effect = self.respond
        self.enterContext(patch("smoke.time.sleep"))
        self.env = {"SPRING_DATASOURCE_PASSWORD": "test-only-value"}
        self.routes = {
            "/": (200, "text/html", b"""
                <script src="/assets/app-a1.js"></script>
                <link rel="stylesheet" href="/assets/app-b2.css">
                <link rel="icon" href="/assets/logo.svg">
            """),
            "/assets/app-a1.js": (200, "text/javascript", b"main()"),
            "/assets/app-b2.css": (200, "text/css", b"body{}"),
            "/assets/logo.svg": (200, "image/svg+xml", b"<svg/>"),
            "/actuator/health/liveness": (200, "application/json", b'{"status":"UP"}'),
            "/actuator/health/readiness": (200, "application/json", b'{"status":"UP"}'),
            "/actuator/health/cache": (200, "application/json", b'{"status":"UP"}'),
            "/actuator/health": (403, "text/plain", b""),
            "/actuator/env": (403, "text/plain", b""),
            "/api/private": (403, "text/plain", b""),
            "/api/demo/desk": (403, "text/plain", b""),
            "/api/v1/auth/me": (403, "text/plain", b""),
            "/api/v1/ai/capabilities": (403, "text/plain", b""),
            "/api/v1/connectors/connections": (403, "text/plain", b""),
        }

    def respond(self, method, path):
        self.assertEqual("GET", method)
        response = self.http.return_value.getresponse.return_value.__enter__.return_value
        response.status, response.headers.get_content_type.return_value, response.read.return_value = self.routes[path]

    def test_checks_packaged_page_referenced_assets_probes_and_restricted_paths(self):
        jar = self.jar
        smoke.verify(jar, "java", self.env)
        command = self.launch.call_args.args[0]
        self.assertEqual(["java", "-jar", str(jar.resolve())], command[:3])
        self.assertEqual(jar.resolve().parent, self.launch.call_args.kwargs["cwd"])
        self.assertIn("--server.address=127.0.0.1", command)
        host, port = self.http.call_args.args
        self.assertEqual("127.0.0.1", host)
        self.assertGreater(port, 0)
        self.assertIn(f"--server.port={port}", command)
        self.assertNotIn("test-only-value", str(command))
        self.assertCountEqual([call("GET", path) for path in self.routes], self.http.return_value.request.call_args_list)
        self.process.terminate.assert_called_once()
        self.process.wait.assert_called_once()

    def test_each_launch_rechecks_the_actual_working_directory(self):
        smoke.verify(self.jar, "java", self.env)
        self.launch.reset_mock()
        self.http.reset_mock()
        (self.jar.parent / "config").mkdir()
        (self.jar.parent / "config/application-demo.yml").write_text("spring.flyway.enabled: false\n")
        with self.assertRaises(ValueError):
            smoke.verify(self.jar, "java", self.env)
        self.launch.assert_not_called()
        self.http.assert_not_called()

    def test_replaced_package_stops_before_second_child(self):
        smoke.verify(self.jar, "java", self.env)
        self.contents.side_effect = ValueError("unexpected script")
        with self.assertRaisesRegex(ValueError, "unexpected script"):
            smoke.verify(self.jar, "java", self.env)
        self.assertEqual(self.contents.call_count, 2)
        self.launch.assert_called_once()

    def test_missing_role_stops_before_starting_the_java_process(self):
        with ZipFile(self.jar, "w") as jar:
            jar.writestr("BOOT-INF/classes/application.properties", "spring.application.name=workbench\n")
            jar.writestr("BOOT-INF/classes/application-demo.properties", "")
        with self.assertRaisesRegex(ValueError, "runtimeRole"):
            smoke.verify(self.jar, "java", self.env)
        self.launch.assert_not_called()
        self.http.assert_not_called()

    def test_rejects_broken_responses_without_echoing_their_contents(self):
        for path, reply in (
                ("/", (200, "text/html", b'<script src="/assets/app-a1.js"></script>')),
                ("/assets/app-a1.js", (200, "text/html", b"<html></html>")),
                ("/assets/app-b2.css", (200, "text/css", b"")),
                ("/assets/logo.svg", (404, "text/plain", b"test-only-value")),
                ("/actuator/health/cache", (200, "application/json", b'{"status":"DOWN"}')),
                ("/actuator/health/liveness", (200, "text/plain", b"test-only-value")),
                ("/api/private", (200, "text/plain", b"test-only-value"))):
            with self.subTest(path=path), patch.dict(self.routes, {path: reply}):
                self.process.reset_mock()
                with self.assertRaises(RuntimeError) as result:
                    smoke.verify(self.jar, "java", self.env)
                self.assertNotIn("test-only-value", str(result.exception))
                self.process.terminate.assert_called_once()
                self.process.wait.assert_called_once()

    def test_exited_process_is_reaped_without_probing_another_application(self):
        self.process.poll.return_value = 1
        with self.assertRaises(RuntimeError):
            smoke.verify(self.jar, "java", self.env)
        self.http.assert_not_called()
        self.process.wait.assert_called_once()

    def test_startup_timeout_kills_and_reaps_stalled_process(self):
        self.http.side_effect = ConnectionRefusedError()
        self.process.wait.side_effect = [subprocess.TimeoutExpired("java", 10), -9]
        with patch("smoke.time.monotonic", side_effect=[0, 1, 100]), self.assertRaises(RuntimeError):
            smoke.verify(self.jar, "java", self.env)
        self.assertEqual(2, self.http.call_count)
        self.process.terminate.assert_called_once()
        self.process.kill.assert_called_once()
        self.assertEqual(2, self.process.wait.call_count)
