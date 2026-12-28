"""Offline preview checks under the existing delivery test discovery entry point."""
import hashlib
from io import BytesIO
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
import warnings
from zipfile import ZipFile

from preview import check_release

HERE = Path(__file__).resolve().parent / "preview"
sys.path.insert(0, str(HERE.parents[2] / "tools"))
import toolchain


def row(name, data):
    return f"{hashlib.sha256(data).hexdigest()}  {name}\n"


def library(name):
    data = BytesIO()
    with ZipFile(data, "w") as archive:
        archive.writestr(name.rsplit("/", 1)[0] + "/", b"")
        archive.writestr(name, b"SELECT 1;")
    return data.getvalue()


def check_contents(resources, jar, approved, previous=None):
    # Small ZIPs exercise the file layer only. test_package.py uses the actual Boot artifact.
    expected = check_release.approved_sources(resources, approved, previous)
    with ZipFile(jar) as archive:
        check_release.check_files(archive, expected)


class PreviewTest(unittest.TestCase):
    def test_only_launch_configuration_blocks_reuse(self):
        for name in ("application.jar", "application-demo.jar", "application.log", "application-demo.log"):
            (self.root / name).touch()
        check_release.check_working_directory(self.root)
        for name in ("application.properties", "application-demo.yaml", "application.yml",
                     "application.xml", "application-demo.xml", "loader.properties"):
            overlay = self.root / name
            overlay.touch()
            with self.subTest(name=name), self.assertRaises(ValueError):
                check_release.check_working_directory(self.root)
            overlay.unlink()

    def test_no_alternative_initialization_or_flyway_exclusion(self):
        role = b"spring.flyway.placeholders.runtimeRole=${spring.datasource.username}\n"
        for entry in (b"spring.sql.init.mode=always", b"spring.sql.init.schema-locations=classpath:example.sql",
                      b"spring.datasource.hikari.connection-init-sql=SELECT 1",
                      b"spring.datasource.hikari.connectionInitSql=SELECT 1",
                      b"spring.autoconfigure.exclude=org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration"):
            with self.subTest(setting=entry), self.assertRaises(ValueError):
                check_release.check_settings("application.properties", role + entry)

    def test_required_role_is_unambiguous_in_base_settings(self):
        role = b"spring.flyway.placeholders.runtimeRole=${spring.datasource.username}"
        check_release.check_settings("application.properties", b"# base\r\n" + role.replace(b"=", b" : ") + b"\r\n")
        check_release.check_settings("application-demo.properties", b"spring.flyway.out-of-order=true\n")
        for extra in (role, b"spring.flyway.locations=classpath:other", b"spring.config.import=other",
                      b"#---", b"spring.application.name=test\\\ncontinued"):
            with self.subTest(extra=extra), self.assertRaises(ValueError):
                check_release.check_settings("application.properties", role + b"\n" + extra)

    def test_datasource_comes_from_the_launcher(self):
        role = b"spring.flyway.placeholders.runtimeRole=${spring.datasource.username}\n"
        timeouts = (b"spring.datasource.hikari.connection-timeout=3000\n"
                    b"spring.datasource.hikari.validation-timeout=1200\n"
                    b"spring.datasource.hikari.data-source-properties[connectTimeout]=3\n"
                    b"spring.datasource.hikari.data-source-properties[socketTimeout]=5\n")
        for name, base in [("application.properties", role), ("application-demo.properties", b"")]:
            check_release.check_settings(name, base + timeouts)
            for entry in (b"url=jdbc:postgresql://localhost/other", b"username=other",
                          b"hikari.jdbcUrl=${spring.datasource.url}_other", b"hikari.username=other",
                          b"hikari.data-source-properties[user]=other"):
                with self.subTest(name=name, entry=entry), self.assertRaises(ValueError):
                    check_release.check_settings(name, base + timeouts + b"spring.datasource." + entry)

    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.root = Path(work.name)
        self.approved = self.root / "approved.sha256"

    def test_routes_binding_restore_and_authorized_content(self):
        self.run_component()

    def test_delivery_uses_the_project_jdk_when_the_host_disagrees(self):
        local = self.root / ".local/dev"
        local.mkdir(parents=True)
        project = self.root / "project jdk"
        host = self.root / "host jdk"
        suffix = ".exe" if os.name == "nt" else ""
        for home in (project, host):
            (home / "bin").mkdir(parents=True)
            for tool in ("java", "javac"):
                binary = home / "bin" / (tool + suffix)
                binary.touch()
                binary.chmod(0o755)
        (local / "java-home").write_text(str(project), encoding="utf-8-sig")
        with patch.object(toolchain, "ROOT", self.root), \
                patch.dict(os.environ, JAVA_HOME=str(host), JAVA_HOME_21_X64=str(host)), \
                patch.object(subprocess, "run") as run:
            self.run_component()
        self.assertEqual([Path(call.args[0][0]) for call in run.call_args_list],
                         [project / "bin" / (name + suffix) for name in ("javac", "java")])

    def run_component(self):
        # Delivery tests also run before setup-java on hosted runners.
        local = HERE.parents[2] / ".local/dev/java-home"
        candidates = [os.environ.get("JAVA_HOME_21_X64"), os.environ.get("JAVA_HOME")]
        if local.is_file():
            candidates.append(local.read_text(encoding="utf-8-sig").strip())
        bins = [str(Path(home) / "bin") for home in candidates if home and Path(home).is_absolute()]
        javac = shutil.which("javac", path=os.pathsep.join([*bins, os.environ.get("PATH", "")]))
        if not javac:
            if os.environ.get("GITHUB_ACTIONS"):
                self.fail("Preview checks require a JDK")
            self.skipTest("Preview checks require a JDK")
        java = shutil.which("java", path=str(Path(javac).resolve().parent))
        self.assertIsNotNone(java)
        subprocess.run([javac, "--release", "17", "-encoding", "UTF-8", "-proc:none",
                        "-d", self.root, HERE / "PreviewContinuity.java", HERE / "PreviewContinuityTest.java"],
                       check=True)
        subprocess.run([java, "-cp", self.root, "preview.PreviewContinuityTest"], check=True)

    def test_schema_source_and_jar_drift(self):
        resources = self.root / "resources"
        jar = self.root / "candidate.jar"
        names = ["db/migration/base.sql", "demo/grants.sql"]
        for name in names:
            path = resources / name
            path.parent.mkdir(parents=True)
            path.write_bytes(name.encode())
        self.approved.write_text("".join(row(n, n.encode()) for n in names))

        def pack(entries):
            with ZipFile(jar, "w") as archive:
                for name, data in entries:
                    archive.writestr("BOOT-INF/classes/" + name, data)

        def verify():
            check_contents(resources, jar, self.approved)

        valid = [(n, n.encode()) for n in names]
        pack(valid)
        verify()
        (resources / names[1]).write_bytes(b"")
        with self.assertRaises(ValueError):
            verify()
        (resources / names[1]).write_bytes(names[1].encode())
        for entries in [valid[:1], valid + [("demo/extra.sql", b"")],
                        [valid[0], (names[1], b"")], valid + valid[:1]]:
            with self.subTest(count=len(entries)), warnings.catch_warnings():
                warnings.filterwarnings("ignore", "Duplicate name", UserWarning)
                pack(entries)
                with self.assertRaises(ValueError):
                    verify()

    def plain_zip(self):
        resources = self.root / "resources"
        jar = self.root / "candidate.jar"
        base = ["db/migration/V1__base.sql", "demo/V10__grant.sql"]
        with ZipFile(jar, "w") as archive:
            for name in base:
                path = resources / name
                path.parent.mkdir(parents=True)
                path.write_bytes(b"SELECT 1;")
                archive.writestr("BOOT-INF/classes/" + name, path.read_bytes())
        self.approved.write_text("".join(row(n, b"SELECT 1;") for n in base))
        return resources, jar

    def test_resource_link_cannot_hide_an_addition_from_a_stale_jar(self):
        resources, jar = self.plain_zip()
        actual = resources / "elsewhere"
        actual.mkdir()
        (actual / "V2__next.sql").write_bytes(b"SELECT 2;")
        try:
            (resources / "demo/linked").symlink_to(actual, target_is_directory=True)
        except OSError:
            self.skipTest("Directory symlinks unavailable")
        with self.assertRaisesRegex(ValueError, "link"):
            check_release.verify_schema(resources, jar, self.approved)

    def test_regular_files_alone_cannot_prove_boot_discovery(self):
        resources, jar = self.plain_zip()
        with self.assertRaises(ValueError):
            check_release.verify_schema(resources, jar, self.approved)

    def test_schema_checks_both_flyway_locations_on_the_boot_classpath(self):
        resources = self.root / "resources"
        jar = self.root / "candidate.jar"
        base = ["db/migration/V1__base.sql", "demo/V10__grant.sql"]
        for name in base:
            path = resources / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(b"SELECT 1;")
        self.approved.write_text("".join(row(n, b"SELECT 1;") for n in base))

        def check(extra):
            with ZipFile(jar, "w") as archive:
                for name in base:
                    archive.writestr("BOOT-INF/classes/" + name, b"SELECT 1;")
                # Real framework libraries include unrelated SQL resources.
                archive.writestr("BOOT-INF/lib/framework.jar", library("org/example/schema.sql"))
                for name, data in extra.items():
                    archive.writestr(name, data)
            check_contents(resources, jar, self.approved)

        check({})
        mixed = {"BOOT-INF/classes/db/migration/V2__next.SQL": b"SELECT 2;"}
        dependency = {"BOOT-INF/lib/extra.jar": library("demo/V11__next.sql")}
        for index, extra in enumerate([
            mixed | dependency, mixed, dependency,
            {"BOOT-INF/classes/demo/V11__grant.sQl": b"SELECT 2;"},
            {"BOOT-INF/lib/extra.jar": library("db/migration/sub/V2__next.SQL")},
            {"BOOT-INF/lib/extra.jar": library(base[0])},
            {"db/migration/V2__outside.sql": b"SELECT 2;"},
            {"demo/V11__outside.SQL": b"SELECT 2;"},
            {"BOOT-INF/lib/broken.jar": b"not an archive"},
        ]):
            with self.subTest(index=index, entry=list(extra)), self.assertRaises(ValueError):
                check(extra)

        # An extra source alone is a mismatch even when the JAR still matches the old list.
        (resources / "demo/V11__grant.sQl").write_bytes(b"SELECT 2;")
        with self.assertRaises(ValueError):
            check({})
        (resources / "demo/V11__grant.sQl").unlink()
        (resources / "example.sql").write_bytes(b"unrelated")
        check({"BOOT-INF/classes/example.sql": b"unrelated"})

    def test_rollback_detects_changed_or_missing_dependency(self):
        root = self.root / "releases"
        previous = root / "previous"
        previous.mkdir(parents=True)
        dep = previous / "engine"
        dep.write_bytes(b"initial")
        listing = previous / "files.sha256"
        listing.write_text(row(dep.name, dep.read_bytes()))
        nested = "previous/files.sha256"
        self.approved.write_text(row(nested, listing.read_bytes()))

        def verify():
            check_release.verify_rollback(root, self.approved, [nested])

        verify()
        dep.write_bytes(b"changed")
        with self.assertRaises(ValueError):
            verify()
        listing.write_text(row(dep.name, dep.read_bytes()))
        with self.assertRaises(ValueError):
            verify()
        listing.write_text(row(dep.name, b"initial"))
        dep.unlink()
        with self.assertRaises(OSError):
            verify()
        result = subprocess.run([sys.executable, "-I", "-B", HERE / "check_release.py",
                                 "rollback", root, self.approved, "--nested", nested],
                                capture_output=True, text=True)
        self.assertEqual(result.returncode, 1)
        self.assertNotIn(str(self.root), result.stderr)

    def test_partial_or_omitted_nested_list_cannot_skip_shared_runtime(self):
        previous = self.root / "old"
        previous.mkdir()
        runtime = previous / "runtime.sha256"
        runtime.write_bytes(row("engine", b"old").encode())
        overlay = previous / "overlay.sha256"
        overlay.write_bytes(row("entry", b"start").encode())
        (previous / "entry").write_bytes(b"start")
        self.approved.write_text(row("old/overlay.sha256", overlay.read_bytes()) +
                                 row("old/runtime.sha256", runtime.read_bytes()))
        for options in ([], ["--nested", "old/overlay.sha256"]):
            result = subprocess.run([sys.executable, "-I", "-B", HERE / "check_release.py",
                                     "rollback", self.root, self.approved, *options],
                                    capture_output=True, text=True)
            self.assertEqual(result.returncode, 1)
            self.assertNotIn(str(self.root), result.stderr)
        (previous / "engine").write_bytes(b"old")
        check_release.verify_rollback(self.root, self.approved)
        (previous / "engine").write_bytes(b"changed")
        with self.assertRaises(ValueError):
            check_release.verify_rollback(self.root, self.approved)

    @unittest.skipUnless(os.name == "posix", "Unix executable bit")
    def test_rollback_requires_listed_runnable_program(self):
        program = self.root / "engine"
        program.write_bytes(b"old")
        listing = self.root / "runtime.sha256"
        listing.write_bytes(row("engine", b"old").encode())
        self.approved.write_text(row("runtime.sha256", listing.read_bytes()))
        program.chmod(0o600)
        with self.assertRaises(ValueError):
            check_release.verify_rollback(self.root, self.approved, executable=["engine"])
        program.chmod(0o700)
        check_release.verify_rollback(self.root, self.approved, executable=["engine"])
        other = self.root / "other"
        other.write_bytes(b"old")
        other.chmod(0o700)
        with self.assertRaises(ValueError):
            check_release.verify_rollback(self.root, self.approved, executable=["other"])

    def test_schema_upgrade_keeps_previous_scripts_even_with_new_inventory(self):
        resources = self.root / "resources"
        previous = self.root / "previous.sha256"
        jar = self.root / "candidate.jar"
        old = {"db/migration/V1__base.sql": b"base", "demo/V10__grant.sql": b"grant"}
        previous.write_text("".join(row(n, v) for n, v in old.items()))

        def check(entries):
            self.approved.write_text("".join(row(n, v) for n, v in entries.items()))
            with ZipFile(jar, "w") as archive:
                for name, data in entries.items():
                    path = resources / name
                    path.parent.mkdir(parents=True, exist_ok=True)
                    path.write_bytes(data)
                    archive.writestr("BOOT-INF/classes/" + name, data)
            check_contents(resources, jar, self.approved, previous=previous)

        candidate = {**old, "db/migration/V2__next.sql": b"next"}
        check(candidate)
        candidate["demo/V11__grant.sQl"] = b"more"
        check(candidate)
        for name in old:
            with self.subTest(script=name), self.assertRaises(ValueError):
                check({**candidate, name: b"replacement"})
        (resources / "db/migration/V1__base.sql").unlink()
        with self.assertRaises(ValueError):
            check({n: v for n, v in candidate.items() if n != "db/migration/V1__base.sql"})

    def test_shared_runtime_stays_under_root(self):
        root = self.root / "releases"
        actual = root / "shared"
        actual.mkdir(parents=True)
        (actual / "engine").write_bytes(b"")
        link = root / "linked"
        try:
            link.symlink_to(actual, target_is_directory=True)
        except OSError:
            self.skipTest("Directory symlinks unavailable")
        self.approved.write_text(row("linked/engine", b""))
        check_release.verify_rollback(root, self.approved)
        link.unlink()
        (self.root / "engine").write_bytes(b"")
        link.symlink_to(self.root, target_is_directory=True)
        with self.assertRaises(ValueError):
            check_release.verify_rollback(root, self.approved)

    def test_empty_ambiguous_or_unreviewed_inventory_stops(self):
        for names in [[], ["x", "x"], ["../x"], ["/x"], ["a/./x"], [r"a\x"], ["a:x"]]:
            with self.subTest(names=names), self.assertRaises(ValueError):
                check_release.inventory(row(n, b"").rstrip() for n in names)
        self.approved.write_text(row("x", b""))
        with self.assertRaises(ValueError):
            check_release.verify_rollback(self.root, self.approved, ["other"])
