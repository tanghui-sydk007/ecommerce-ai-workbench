from contextlib import redirect_stdout
from io import StringIO
import os
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

import services


class LocalServicesTest(unittest.TestCase):
    def setUp(self):
        self.root = Path(self.enterContext(TemporaryDirectory())).resolve()
        self.local = self.root / ".local/dev"
        self.enterContext(patch.object(services, "ROOT", self.root))
        self.enterContext(patch("os.environ", {}))
        self.enterContext(patch("subprocess.run", self.docker))
        self.log = self.enterContext(redirect_stdout(StringIO()))
        self.commands = []
        self.envs = {}
        self.fail_at = None
        self.ports = {("postgres", "5432"): "127.0.0.1:45203\n", ("redis", "6379"): "127.0.0.1:38011\n"}

    def docker(self, command, *, cwd, env, check, **kwargs):
        self.assertTrue(check)
        self.assertEqual(cwd, services.ROOT)
        self.assertEqual(command[:2], ["docker", "compose"])
        self.assertEqual(command[command.index("--env-file") + 1], os.devnull)
        name = command[command.index("-p") + 1]
        args = command[command.index("compose.yaml") + 1:]
        self.commands.append((name, *args))
        self.envs[name] = env
        if args[0] == self.fail_at:
            raise subprocess.CalledProcessError(1, command)
        output = self.ports[tuple(args[1:])] if args[0] == "port" else None
        return subprocess.CompletedProcess(command, 0, stdout=output)

    def test_run_reuses_credentials_and_stop_preserves_data(self):
        with services.connection({}, verify=False, external=False) as first:
            name = self.commands[-1][0]
            self.assertEqual(first["SPRING_DATASOURCE_URL"], "jdbc:postgresql://127.0.0.1:15432/workbench")
            self.assertEqual(first["SPRING_DATA_REDIS_PORT"], "16379")
            self.assertNotEqual(first["SPRING_DATASOURCE_PASSWORD"], first["SPRING_FLYWAY_PASSWORD"])
            self.assertTrue(all(key.startswith("SPRING_") for key in first))
        with self.assertRaises(KeyboardInterrupt):
            with services.connection({}, verify=False, external=False) as second:
                self.assertEqual(first, second)
                raise KeyboardInterrupt
        (self.local / "db-password").write_text("", encoding="utf-8")
        services.stop({})
        self.assertEqual([(n, cmd) for n, cmd, *_ in self.commands], [(name, "up"), (name, "up"), (name, "stop")])
        self.assertNotIn("--volumes", str(self.commands))

    def test_development_overrides_are_only_passed_in_environment(self):
        os.environ.update(WORKBENCH_PG_PORT="15433", WORKBENCH_REDIS_PORT="16380",
                          WORKBENCH_DB_PASSWORD="app-secret", WORKBENCH_MIGRATION_PASSWORD="migration-secret")
        with services.connection({}, verify=False, external=False) as config:
            self.assertEqual(config["SPRING_DATASOURCE_URL"], "jdbc:postgresql://127.0.0.1:15433/workbench")
            self.assertEqual(config["SPRING_DATA_REDIS_PORT"], "16380")
            self.assertEqual(config["SPRING_DATASOURCE_PASSWORD"], "app-secret")
            self.assertEqual(config["SPRING_FLYWAY_PASSWORD"], "migration-secret")
        self.assertNotIn("secret", str(self.commands))
        self.assertNotIn("secret", self.log.getvalue())
        self.assertFalse(self.local.exists())

    def test_project_names_follow_workspace_even_with_a_copied_legacy_marker(self):
        services.stop({})
        original = self.commands[-1][0]
        self.assertNotEqual(original, "ai-ops-workbench")
        self.local.mkdir(parents=True)
        marker = self.local / "legacy-project"
        marker.write_text(".\n", encoding="utf-8")
        services.stop({})
        self.assertEqual(original, self.commands[-1][0])
        marker.write_text(str(self.root) + "\n", encoding="utf-8-sig")
        services.stop({})
        self.assertEqual(self.commands[-1], ("ai-ops-workbench", "stop"))
        copied = self.root / "copy"
        (copied / ".local/dev").mkdir(parents=True)
        (copied / ".local/dev/legacy-project").write_bytes(marker.read_bytes())
        with patch.object(services, "ROOT", copied):
            services.stop({})
        self.assertNotIn(self.commands[-1][0], (original, "ai-ops-workbench"))

    def test_concurrent_verifications_use_disposable_projects_and_published_ports(self):
        os.environ.update(WORKBENCH_PG_PORT="invalid", WORKBENCH_REDIS_PORT="invalid",
                          WORKBENCH_DB_PASSWORD="developer", WORKBENCH_MIGRATION_PASSWORD="developer")
        with services.connection({}, verify=True, external=False) as first:
            one = self.commands[-1][0]
            with services.connection({}, verify=True, external=False) as second:
                two = self.commands[-1][0]
                self.assertNotEqual(one, two)
                self.assertEqual(second["SPRING_DATASOURCE_URL"], "jdbc:postgresql://127.0.0.1:45203/workbench")
                self.assertEqual(second["SPRING_DATA_REDIS_PORT"], "38011")
                keys = ("SPRING_DATASOURCE_PASSWORD", "SPRING_FLYWAY_PASSWORD")
                secrets = {connection[k] for connection in (first, second) for k in keys}
                self.assertEqual(len(secrets), 4)
                self.assertNotIn("developer", secrets)
                for env in self.envs.values():
                    self.assertEqual(env["WORKBENCH_PG_PORT"], "0")
                    self.assertEqual(env["WORKBENCH_REDIS_PORT"], "0")
            self.assertEqual(self.commands[-1], (two, "down", "--volumes"))
        self.assertEqual(self.commands[-1], (one, "down", "--volumes"))
        self.assertFalse(self.local.exists())

    def test_failed_start_or_verification_always_cleans_up_only_the_test_project(self):
        services.stop({})
        development = self.commands[-1][0]
        for step, error in (("up", subprocess.CalledProcessError), ("port", subprocess.CalledProcessError),
                            (None, KeyboardInterrupt), (None, RuntimeError)):
            with self.subTest(step=step, error=error), self.assertRaises(error):
                self.commands.clear()
                self.fail_at = step
                with services.connection({}, verify=True, external=False):
                    raise error()
            project = self.commands[0][0]
            self.assertNotEqual(project, development)
            self.assertEqual(self.commands[-1], (project, "down", "--volumes"))

    def test_service_interruption_is_local_to_the_temporary_project(self):
        with services.connection({}, verify=False, external=False):
            development = self.commands[-1][0]
            with services.local_project({}, temporary=True) as (project, db):
                self.assertTrue(project.temporary)
                self.assertNotEqual(project.name, development)
                self.assertEqual(db["SPRING_DATA_REDIS_PORT"], "38011")
                project.compose("stop", "redis")
            self.assertEqual(self.commands[-2:], [
                (project.name, "stop", "redis"), (project.name, "down", "--volumes")
            ])
            self.assertFalse(any(cmd[0] == development and cmd[1] != "up" for cmd in self.commands))

    def test_invalid_or_conflicting_development_port_prevents_start(self):
        for value in ("0", "65536", "8\n", "１２", "abc", "16379"):
            os.environ["WORKBENCH_PG_PORT"] = value
            with self.subTest(value=value), self.assertRaises(ValueError):
                with services.connection({}, verify=False, external=False):
                    self.fail("invalid port accepted")
        self.assertFalse(self.commands)

    def test_empty_saved_password_is_not_replaced(self):
        self.local.mkdir(parents=True)
        password = self.local / "db-password"
        password.write_text("", encoding="utf-8")
        with self.assertRaises(ValueError):
            with services.connection({}, verify=False, external=False):
                self.fail("empty password accepted")
        self.assertEqual(password.read_bytes(), b"")
        self.assertFalse(self.commands)

    def test_published_port_must_be_unambiguous_and_on_loopback(self):
        for value in ("0.0.0.0:3000", "127.0.0.1:0", "127.0.0.1:65536", "127.0.0.1:1\n127.0.0.1:2"):
            self.ports["redis", "6379"] = value
            with self.subTest(value=value), self.assertRaises((RuntimeError, ValueError)):
                with services.connection({}, verify=True, external=False):
                    self.fail("unsafe mapping accepted")
            self.assertEqual(self.commands[-1][1:], ("down", "--volumes"))


class ExternalServicesTest(unittest.TestCase):
    def setUp(self):
        self.app = dict(SPRING_DATASOURCE_URL="jdbc:postgresql://127.0.0.1:5432/workbench_it",
                        SPRING_DATASOURCE_USERNAME="runtime", SPRING_DATASOURCE_PASSWORD="app-secret",
                        SPRING_DATA_REDIS_HOST="127.0.0.1", SPRING_DATA_REDIS_PORT="6379")
        self.flyway = dict(SPRING_FLYWAY_USER="migrator", SPRING_FLYWAY_PASSWORD="migration-secret")
        self.enterContext(patch("os.environ", self.app.copy()))
        self.enterContext(patch("subprocess.run", side_effect=AssertionError("unexpected external process")))

    def test_run_without_migration_credentials_disables_flyway_and_ignores_other_settings(self):
        os.environ.update(SPRING_FLYWAY_ENABLED="true", SPRING_FLYWAY_URL="ignored",
                          SPRING_DATA_REDIS_URL="ignored", SPRING_DATASOURCE_HIKARI_JDBC_URL="ignored")
        with services.connection({}, verify=False, external=True) as config:
            self.assertEqual(config, self.app | {"SPRING_FLYWAY_ENABLED": "false"})

    def test_accepts_separate_migration_account_and_redis_credentials(self):
        auth = dict(SPRING_DATA_REDIS_USERNAME="cache", SPRING_DATA_REDIS_PASSWORD="cache-secret")
        os.environ.update(self.flyway, **auth)
        for verify in (True, False):
            with services.connection({}, verify=verify, external=True) as config:
                self.assertEqual(config, self.app | self.flyway | auth)

    def test_external_run_accepts_remote_postgres_but_not_identity_overrides(self):
        os.environ.update(SPRING_DATASOURCE_URL="jdbc:postgresql://db.example.com/app?sslmode=verify-full",
                          SPRING_DATA_REDIS_HOST="cache.example.com")
        with services.connection({}, verify=False, external=True) as config:
            self.assertEqual(config["SPRING_DATASOURCE_URL"], os.environ["SPRING_DATASOURCE_URL"])
        os.environ["SPRING_DATASOURCE_URL"] += "&user=migrator&password=secret"
        with self.assertRaises(ValueError) as error:
            with services.connection({}, verify=False, external=True):
                self.fail("inline credentials accepted")
        self.assertNotIn("secret", str(error.exception))

    def test_missing_or_shared_credentials_fail_before_connecting(self):
        for verify, extra in ((True, {}), (False, {"SPRING_FLYWAY_USER": "migrator"}),
                              (False, {"SPRING_FLYWAY_PASSWORD": "migration-secret"}),
                              (True, self.flyway | {"SPRING_FLYWAY_USER": "runtime"}),
                              (True, self.flyway | {"SPRING_DATASOURCE_USERNAME": "${SPRING_FLYWAY_USER}"}),
                              (False, self.flyway | {"SPRING_FLYWAY_PASSWORD": "app-secret"}),
                              (False, {"SPRING_DATASOURCE_PASSWORD": " "})):
            with patch.dict(os.environ, extra), self.assertRaises(ValueError) as error:
                with services.connection({}, verify=verify, external=True):
                    self.fail("invalid credentials accepted")
            self.assertNotIn("secret", str(error.exception))

    def test_verify_rejects_nonlocal_or_ambiguous_targets_and_default_database(self):
        os.environ.update(self.flyway)
        urls = ("host:5432/db", "127.0.0.1/db", "127.0.0.1:65536/db", "127.0.0.1:5432/workbench",
                "127.0.0.1:5432/db?user=migrator&password=secret")
        invalid = [{"SPRING_DATASOURCE_URL": "jdbc:postgresql://" + target} for target in urls]
        invalid.extend([{"SPRING_DATA_REDIS_HOST": "host"}, {"SPRING_DATA_REDIS_PORT": "0"}])
        for override in invalid:
            with patch.dict(os.environ, override), self.assertRaises(ValueError) as error:
                with services.connection({}, verify=True, external=True):
                    self.fail("unsafe target accepted")
            self.assertNotIn("secret", str(error.exception))
