import os
import shutil
import tempfile
import unittest
from contextlib import contextmanager
from pathlib import Path
from unittest.mock import Mock, patch
from zipfile import ZipFile

import dev


class LauncherTest(unittest.TestCase):
    def test_incremental_output_must_match_sources_before_services(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            source = root / dev.RESOURCES
            compiled = root / "backend/target/classes"
            shutil.copytree(dev.ROOT / dev.RESOURCES, source)
            shutil.copytree(source, compiled)
            old = compiled / "db/migration/V900__previous.sql"
            old.write_text("SELECT 1;")
            with patch.object(dev, "ROOT", root), patch.object(dev.toolchain, "install"), \
                    patch.object(dev.toolchain, "check"), patch.object(dev, "require_free"), \
                    patch.object(dev, "compile_backend", return_value=str(compiled)), \
                    patch.object(dev.services, "connection", side_effect=AssertionError("services reached")) as db:
                with self.assertRaisesRegex(ValueError, "Incremental resources"):
                    dev.main(["dev"])
                old.unlink()
                (compiled / "application-demo.properties").write_text("spring.flyway.out-of-order=true\n")
                with self.assertRaisesRegex(ValueError, "Incremental resources"):
                    dev.main(["dev"])
                db.assert_not_called()

    def test_incremental_launch_rechecks_after_service_setup(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            shutil.copytree(dev.ROOT / dev.RESOURCES, root / dev.RESOURCES)

            @contextmanager
            def setup(*args, **kwargs):
                (root / "application.properties").write_text("spring.flyway.enabled=false\n")
                yield {}

            with patch.object(dev, "ROOT", root), patch.object(dev.toolchain, "install"), \
                    patch.object(dev.toolchain, "check"), patch.object(dev, "require_free"), \
                    patch.object(dev, "compile_backend", return_value="fixture"), \
                    patch.object(dev.check_release, "verify_compiled"), \
                    patch.object(dev.services, "connection", setup), \
                    patch.object(dev, "child", side_effect=AssertionError("Java started")) as spawn:
                with self.assertRaisesRegex(ValueError, "External launch"):
                    dev.main(["dev"])
                spawn.assert_not_called()

    def test_build_and_incremental_sources_match_packaged_requirements(self):
        with tempfile.TemporaryDirectory() as tmp:
            source = Path(tmp) / dev.RESOURCES
            shutil.copytree(dev.ROOT / dev.RESOURCES, source)
            dev.check_release.check_sources(source)
            provider = source / "META-INF/services/org.flywaydb.core.extensibility.Plugin"
            provider.parent.mkdir(parents=True)
            provider.touch()
            with self.assertRaisesRegex(ValueError, "Unsupported resource layout"):
                dev.check_release.check_sources(source)
            provider.unlink()
            (source / "db/migration/V1__enable_btree_gist.sql").unlink()
            with self.assertRaisesRegex(ValueError, "Missing initial migration"):
                dev.check_release.check_sources(source)

    def test_missing_runtime_role_stops_before_build_or_service_access(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            resources = root / dev.RESOURCES
            shutil.copytree(dev.ROOT / dev.RESOURCES, resources)
            base = resources / "application.properties"
            original = base.read_text(encoding="utf-8")
            key = "spring.flyway.placeholders.runtimeRole"
            self.assertIn(key, original)
            with patch.object(dev, "ROOT", root), patch.object(dev.toolchain, "install") as install, \
                    patch.object(dev, "execute") as execute, patch.object(dev.services, "connection") as db, \
                    patch.object(dev, "copy_sources") as copy:
                install.side_effect = db.side_effect = AssertionError("reached dependency or database setup")
                for value in ("#" + key, "spring.flyway.placeholders.otherRole"):
                    base.write_text(original.replace(key, value), encoding="utf-8")
                    with self.subTest(entry="build", key=value), self.assertRaises(ValueError):
                        dev.build(root, {})
                    with self.subTest(entry="verify", key=value), self.assertRaises(ValueError):
                        dev.verify(root / "verify", {})
                install.assert_not_called()
                execute.assert_not_called()
                copy.assert_not_called()
                db.assert_not_called()

    def test_acceptance_checks_jar_directory_even_when_project_root_is_clean(self):
        with tempfile.TemporaryDirectory() as tmp, patch.object(dev.check_release, "verify_build"):
            jar = Path(tmp) / "workbench.jar"
            with ZipFile(jar, "w") as archive:
                for name in ("static/index.html", "application.properties", "db/migration/V1__enable_btree_gist.sql"):
                    archive.writestr("BOOT-INF/classes/" + name, b"")
            dev.check_jar(jar)
            (jar.parent / "application.properties").write_text("spring.flyway.sql-migration-prefix=Z\n")
            with self.assertRaises(ValueError):
                dev.check_jar(jar)
            dev.check_jar(jar, cwd=dev.ROOT)

    def test_migration_links_stop_before_build_or_verification_copy(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            resources = root / dev.RESOURCES
            (resources / "db/migration").mkdir(parents=True)
            (resources / "db/migration/V1__base.sql").touch()
            (resources / "demo").mkdir()
            (resources / "demo/V10__demo.sql").touch()
            try:
                (resources / "demo/linked").symlink_to(resources / "db/migration", target_is_directory=True)
            except OSError:
                self.skipTest("Directory symlinks unavailable")
            with patch.object(dev, "ROOT", root), patch.object(dev, "copy_sources") as copy, \
                    patch.object(dev.toolchain, "install") as install, patch.object(dev.services, "connection") as db:
                with self.assertRaisesRegex(ValueError, "link"):
                    dev.build(root, {})
                with self.assertRaisesRegex(ValueError, "link"):
                    dev.verify(root / "verify", {})
                copy.assert_not_called()
                install.assert_not_called()
                db.assert_not_called()

    def test_recheck_existing_package_before_services(self):
        with tempfile.TemporaryDirectory() as tmp, patch.object(dev, "ROOT", Path(tmp)), \
                patch.object(dev.toolchain, "check"), patch.object(dev, "require_free"), \
                patch.object(dev.services, "connection") as db:
            jar = dev.ROOT / dev.JAR
            jar.parent.mkdir(parents=True)
            resources = dev.ROOT / dev.RESOURCES
            with ZipFile(jar, "w") as package:
                for name in ["static/index.html", "application.properties", "db/migration/V1__enable_btree_gist.sql",
                             "demo/V10__demo.sql"]:
                    (resources / name).parent.mkdir(parents=True, exist_ok=True)
                    (resources / name).touch()
                    package.writestr("BOOT-INF/classes/" + name, b"")
            for command in ("demo", "foundation", "run"):
                with self.subTest(command=command), self.assertRaises(ValueError):
                    dev.main([command, "--skip-build"])
            db.assert_not_called()

    def test_demo_requires_disposable_services_and_separate_credentials(self):
        with patch.object(dev.toolchain, "environment", return_value={}), patch.object(dev.toolchain, "check"), \
                patch.object(dev, "check_jar"), patch.object(dev, "child") as child, \
                patch.object(dev.services, "connection") as connect, patch.object(dev, "wait_for_exit"), \
                patch.object(dev, "require_free"), patch.object(dev.smoke, "_wait_for_readiness"), \
                patch.object(dev.smoke, "_get") as probe, patch.object(dev.demo, "instructions") as show:
            connect.return_value.__enter__.return_value = {}
            dev.main(["demo", "--skip-build"])
            connect.assert_called_once_with({}, verify=True, external=False)
            command, runtime, _ = child.call_args.args
            probe.assert_called_once_with(int(runtime["SERVER_PORT"]), "/api/demo/desk", expected=401)
            show.assert_called_once_with(runtime)
            self.assertEqual("127.0.0.1", runtime["SERVER_ADDRESS"])
            self.assertEqual("demo", runtime["SPRING_PROFILES_ACTIVE"])
            self.assertEqual(runtime["SPRING_FLYWAY_LOCATIONS"],
                             ",".join("classpath:" + loc.rstrip("/") for loc in dev.check_release.SQL_LOCATIONS))
            self.assertNotEqual(runtime["SPRING_FLYWAY_PLACEHOLDERS_EAST"], runtime["SPRING_FLYWAY_PLACEHOLDERS_WEST"])
            codes = {runtime["WORKBENCH_DEMO_" + user] for user in dev.demo.USERS}
            self.assertEqual(4, len(codes))
            self.assertTrue(all(len(code) == 32 and code not in str(command) for code in codes))
            self.assertFalse(codes.intersection(dev.demo.settings().values()))
        with patch("sys.stderr"), self.assertRaises(SystemExit):
            dev.parse_args(["demo", "--external"])

    def test_demo_stops_before_showing_credentials_on_occupied_port(self):
        with patch.object(dev.toolchain, "check"), patch.object(dev.socket, "socket", side_effect=OSError), \
                patch.object(dev.services, "connection") as connect, patch.object(dev.demo, "instructions") as show:
            with self.assertRaisesRegex(RuntimeError, "SERVER_PORT"):
                dev.main(["demo", "--skip-build"])
            connect.assert_not_called()
            show.assert_not_called()

    def test_foundation_requires_disposable_services_and_distinct_random_credentials(self):
        with patch.object(dev.toolchain, "environment", return_value={}), patch.object(dev.toolchain, "check"), \
                patch.object(dev, "check_jar"), patch.object(dev, "child") as child, \
                patch.object(dev.services, "connection") as connect, patch.object(dev, "wait_for_exit"), \
                patch.object(dev, "require_free"), patch.object(dev.smoke, "_wait_for_readiness"), \
                patch.object(dev.smoke, "_get") as probe, patch.object(dev.foundation, "instructions") as show:
            connect.return_value.__enter__.return_value = {}
            dev.main(["foundation", "--skip-build"])
            connect.assert_called_once_with({}, verify=True, external=False)
            command, runtime, _ = child.call_args.args
            probe.assert_called_once_with(int(runtime["SERVER_PORT"]), "/api/v1/auth/me", expected=401)
            show.assert_called_once_with(runtime)
            self.assertEqual("127.0.0.1", runtime["SERVER_ADDRESS"])
            self.assertEqual("foundation", runtime["SPRING_PROFILES_ACTIVE"])
            self.assertEqual("dual", runtime["WORKBENCH_AUTH_MODE"])
            self.assertNotEqual(runtime["WORKBENCH_FOUNDATION_ADMIN_ID"], runtime["WORKBENCH_FOUNDATION_OPERATOR_ID"])
            pw_admin = runtime["WORKBENCH_FOUNDATION_ADMIN_PASSWORD"]
            pw_op = runtime["WORKBENCH_FOUNDATION_OPERATOR_PASSWORD"]
            self.assertNotEqual(pw_admin, pw_op)
            self.assertEqual(32, len(pw_admin))
            self.assertEqual(32, len(pw_op))
            self.assertNotIn(pw_admin, str(command))
            self.assertNotIn(pw_op, str(command))
        with patch("sys.stderr"), self.assertRaises(SystemExit):
            dev.parse_args(["foundation", "--external"])

    def test_foundation_stops_before_showing_credentials_on_occupied_port(self):
        with patch.object(dev.toolchain, "check"), patch.object(dev.socket, "socket", side_effect=OSError), \
                patch.object(dev.services, "connection") as connect, \
                patch.object(dev.foundation, "instructions") as show:
            with self.assertRaisesRegex(RuntimeError, "SERVER_PORT"):
                dev.main(["foundation", "--skip-build"])
            connect.assert_not_called()
            show.assert_not_called()

    def test_jar_interrupt_terminates_child(self):
        peer = Mock()
        peer.poll.return_value = None
        with patch("builtins.print"), patch.object(dev, "check_jar") as check, \
                patch.object(dev.subprocess, "Popen", return_value=peer), \
                patch.object(dev.time, "sleep", side_effect=KeyboardInterrupt):
            with self.assertRaises(KeyboardInterrupt):
                dev.launch(Path("sample.jar"), {"SERVER_PORT": "18080"})
        check.assert_called_once_with(Path("sample.jar"), cwd=dev.ROOT, env={"SERVER_PORT": "18080"})
        peer.terminate.assert_called_once()
        peer.wait.assert_called_once()

    def test_project_restart_rechecks_cwd_before_spawn(self):
        with tempfile.TemporaryDirectory() as folder, patch.object(dev, "child") as spawn, \
                patch.object(dev.check_release, "verify_build"):
            root = Path(folder)
            jar = root / "application.jar"
            dev.start_jar(jar, {}, root)
            (root / "application.properties").write_text("spring.flyway.enabled=false\n")
            with self.assertRaisesRegex(ValueError, "External launch"):
                dev.start_jar(jar, {}, root)
            spawn.assert_called_once()

    def test_a_failed_frontend_stops_the_whole_development_session(self):
        frontend = Mock()
        frontend.poll.return_value = 2
        with self.assertRaisesRegex(RuntimeError, "前端.*2"):
            dev.wait_for_exit(("前端", frontend))

    def test_verification_does_not_replace_development_files(self):
        with tempfile.TemporaryDirectory() as tmp:
            src, dest = Path(tmp) / "source", Path(tmp) / "verify"
            inputs = ["frontend/src/main.ts", "frontend/package-lock.json", "frontend/vite.config.ts",
                      "backend/.mvn/wrapper/maven-wrapper.properties", "backend/pom.xml",
                      "backend/src/test/java/Check.java"]
            excluded = ["frontend/node_modules/pkg/file.js", "frontend/.env.local", "frontend/.npmrc",
                        "frontend/dist/app.js", "backend/target/workbench.jar", ".local/dev/db-password",
                        "backend/pom.xml.bak", "frontend/package.json.old"]
            for name in inputs + excluded:
                (src / name).parent.mkdir(exist_ok=True, parents=True)
                (src / name).write_text("original", encoding="utf-8")
            pack = "AI运营工作台-验收样例.zip"
            with ZipFile(src / pack, "w") as z:
                z.writestr("inputs/context.json", "{}")
                z.writestr("judging/expected.json", "private")
                z.writestr("review/scorecard.json", "private")
            dev.copy_sources(src, dest)
            with ZipFile(dest / pack) as copied:
                self.assertEqual(["inputs/context.json"], copied.namelist())
                self.assertEqual(b"{}", copied.read("inputs/context.json"))
            self.assertTrue(all((dest / name).is_file() for name in inputs))
            self.assertFalse(any((dest / name).exists() for name in excluded))
            (dest / inputs[0]).write_text("changed", encoding="utf-8")
            self.assertEqual((src / inputs[0]).read_text(encoding="utf-8"), "original")

    def test_verify_tests_exact_jar_before_releasing_services(self):
        events = []

        @contextmanager
        def connection(env, *, verify, external):
            self.assertTrue(verify)
            self.assertTrue(external)
            try:
                yield {"SPRING_DATASOURCE_USERNAME": "fixture"}
            finally:
                events.append("released")

        def assemble(root, env, db):
            self.assertNotEqual(root, dev.ROOT)
            self.assertNotIn("SPRING_DATASOURCE_USERNAME", env)
            jar = root / "assembled.jar"
            jar.touch()
            events.append(jar)
            return jar

        def smoke(jar, java, env):
            self.assertEqual(events, [jar])
            self.assertTrue(jar.is_file())
            self.assertEqual(env["SPRING_DATASOURCE_USERNAME"], "fixture")
            raise RuntimeError("unhealthy")

        with patch.object(dev.services, "connection", connection), patch.object(dev, "build", assemble), \
                patch.object(dev.smoke, "verify", smoke), patch.object(dev, "copy_sources"), \
                patch.object(dev.toolchain, "check"):
            with self.assertRaisesRegex(RuntimeError, "unhealthy"):
                dev.main(["verify", "--external"])
        self.assertEqual(events[1], "released")
        self.assertFalse(events[0].exists())

    def test_skip_build_never_invokes_npm_or_maven(self):
        with patch.dict(os.environ, {"SERVER_ADDRESS": "192.0.2.1", "SERVER_PORT": "18333"}), \
                patch.object(dev.toolchain, "check") as check, patch.object(dev, "build") as build, \
                patch.object(dev.services, "connection") as connection, patch.object(dev, "launch") as launch, \
                patch.object(dev, "check_jar") as check_jar, \
                patch.object(dev.toolchain, "environment", return_value={}):
            connection.return_value.__enter__.return_value = {}
            dev.main(["run", "--skip-build"])
            check.assert_called_once_with({}, docker=True, runtime_only=True)
            check_jar.assert_called_once_with(dev.ROOT / dev.JAR, cwd=dev.ROOT, env={})
            build.assert_not_called()
            self.assertEqual(launch.call_args.args[1]["SERVER_ADDRESS"], "127.0.0.1")
            self.assertEqual(launch.call_args.args[1]["SERVER_PORT"], "18333")

    def test_missing_jar_stops_before_services_are_created(self):
        with tempfile.TemporaryDirectory() as folder, patch.object(dev, "ROOT", Path(folder)), \
                patch.object(dev.toolchain, "check"), patch.object(dev.services, "connection") as connect:
            with self.assertRaisesRegex(RuntimeError, "JAR"):
                dev.main(["run", "--skip-build"])
            connect.assert_not_called()

    def test_dev_refuses_conflicting_ports_before_install(self):
        with patch.object(dev.toolchain, "check"), patch.object(dev.toolchain, "install") as install, \
                patch.dict(os.environ, SERVER_PORT="18080", WORKBENCH_WEB_PORT="18080"):
            with self.assertRaisesRegex(ValueError, "端口"):
                dev.main(["dev"])
            install.assert_not_called()

    def test_stop_does_not_require_a_working_jdk(self):
        with patch.object(dev.toolchain, "environment", side_effect=ValueError), \
                patch.object(dev.services, "stop") as stop:
            dev.main(["stop"])
            stop.assert_called_once()
