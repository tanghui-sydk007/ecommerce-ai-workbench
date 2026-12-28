"""Explicit offline checks against a real tools/dev.py build. No application or database."""
from hashlib import sha256
from io import BytesIO
import os
from pathlib import Path
import shutil
import subprocess
import sys
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch
from zipfile import ZipFile

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import check_release

ROOT = Path.cwd()  # Also works in the isolated tree created by tools/dev.py verify.
JAR = ROOT / "backend/target/workbench.jar"
PREFIX = "BOOT-INF/classes/"


def record(name, content):
    return f"{sha256(content).hexdigest()}  {name}\n"


class PackageTest(unittest.TestCase):
    def setUp(self):
        work = TemporaryDirectory()
        self.addCleanup(work.cleanup)
        root = Path(work.name)
        self.resources = root / "resources"
        shutil.copytree(ROOT / "backend/src/main/resources", self.resources)
        self.jar = root / "workbench.jar"
        self.listing = root / "fixture.sha256"
        # Synthetic baseline only, never a delivery approval.
        self.old = root / "old.sha256"
        self.old.write_text("".join(record(p.relative_to(self.resources).as_posix(), p.read_bytes())
                                     for folder in ("db/migration", "demo")
                                     for p in sorted((self.resources / folder).rglob("*"))
                                     if p.is_file() and p.suffix.lower() == ".sql"))
        shutil.copyfile(self.old, self.listing)

    def rebuild(self, *, add=None, omit=()):
        with ZipFile(JAR) as src, ZipFile(self.jar, "w") as dest:
            for entry in src.infolist():
                if entry.filename not in omit:
                    dest.writestr(entry, src.read(entry))
            for name, data in (add or {}).items():
                dest.writestr(name, data)

    def include(self, name):
        script = self.resources / name
        script.parent.mkdir(exist_ok=True, parents=True)
        script.write_bytes(b"SELECT 1;")
        with self.listing.open("a") as out:
            out.write(record(name, script.read_bytes()))
        return script.read_bytes()

    def check(self, ok, jar=None, *, stage=None):
        inputs = ["schema", self.resources, jar or self.jar] if stage is None else [
            "preview", self.resources, jar or JAR, stage]
        result = subprocess.run([sys.executable, "-I", "-B", HERE / "check_release.py",
                                 *inputs, self.listing, "--previous", self.old],
                                capture_output=True, text=True, timeout=60)
        self.assertEqual(result.returncode, 0 if ok else 1, result.stderr)
        if not ok:
            self.assertIn(inputs[0] + " check failed", result.stderr)
            self.assertNotIn(str(self.resources), result.stderr)

    def test_standard(self):
        self.check(True, JAR)

    def test_incremental_classpath_uses_the_same_resolver(self):
        work = self.resources.parent
        classes = work / "classes"
        shutil.copytree(self.resources, classes)
        paths = [classes]
        with ZipFile(JAR) as jar:
            for name in check_release.RESOLVER:
                library = work / name
                library.write_bytes(jar.read("BOOT-INF/lib/" + name))
                paths.append(library)

        def verify():
            check_release.verify_compiled(self.resources, classes, os.pathsep.join(map(str, paths)),
                                          check_release.check_sources(self.resources))

        # A configured JDK must suffice even when PATH provides no Java tools.
        with patch.dict(os.environ):
            if os.environ.get("JAVA_HOME"):
                os.environ["PATH"] = str(work)
            verify()
        extra = classes / "db/migration/V900__previous.sql"
        extra.write_bytes(b"SELECT 1;")
        with self.assertRaisesRegex(ValueError, "Incremental resources"):
            verify()
        extra.unlink()
        # A pure byte comparison would let this pass in both trees.
        for directory in (classes, self.resources):
            (directory / "demo/V01__duplicate.sql").write_bytes(b"SELECT 1;")
        with self.assertRaisesRegex(ValueError, "Cannot resolve migrations"):
            verify()

    def test_display_reference_does_not_accept_an_arbitrary_jar(self):
        with self.assertRaisesRegex(ValueError, "PR #31"):
            check_release.verify_display_baseline(JAR)

    def test_configuration_cannot_redirect_connections_or_change_initialization(self):
        for name, override in [
                ("application.properties", b"spring.datasource.hikari.jdbc-url=${spring.datasource.url}_other"),
                ("application-demo.properties", b"spring.datasource.hikari.username=other"),
                ("application-demo.properties", b"spring.sql.init.mode=always"),
                ("application-demo.properties", b"spring.datasource.hikari.connection-init-sql=SELECT 1 / 0"),
                ("application.properties",
                 b"spring.autoconfigure.exclude=org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration")]:
            with self.subTest(name=name, override=override):
                config = self.resources / name
                before = config.read_bytes()
                config.write_bytes(before + b"\n" + override + b"\n")
                self.rebuild(add={PREFIX + name: config.read_bytes()}, omit={PREFIX + name})
                try:
                    self.check(False)
                    # Exercise the loaded properties independently of Python's early rejection.
                    if override.startswith(b"spring.datasource."):
                        with ZipFile(self.jar) as archive, self.assertRaisesRegex(ValueError, "Cannot resolve"):
                            check_release.verify_contents(archive, self.jar, check_release.source_inventory(self.resources),
                                                          java=None, guests=None)
                finally:
                    config.write_bytes(before)

    def test_matching_source_and_jar_still_need_the_base_runtime_role(self):
        base = self.resources / "application.properties"
        demo = self.resources / "application-demo.properties"
        role = b"spring.flyway.placeholders.runtimeRole=${spring.datasource.username}"
        original, extra = base.read_bytes(), demo.read_bytes()
        self.assertIn(role, original)
        for case, replacement, overlay in [
                ("missing", b"", b""), ("comment", b"#" + role, b""),
                ("demo only", b"", role), ("blank", role.split(b"=")[0] + b"=", b""),
                ("wrong binding", role.replace(b"username", b"other"), b"")]:
            with self.subTest(case=case):
                base.write_bytes(original.replace(role, replacement))
                demo.write_bytes(extra + b"\n" + overlay + b"\n")
                entries = {PREFIX + path.name: path.read_bytes() for path in (base, demo)}
                self.rebuild(add=entries, omit=entries)
                self.check(False)

    def stage(self, jar):
        stage = self.resources.parent / "stage"
        target = stage / "server/workbench.jar"
        guest = "io/github/aiops/workbench/demo/DemoAccounts.class"
        overlay = stage / "guests" / guest
        target.parent.mkdir(parents=True)
        overlay.parent.mkdir(parents=True)
        with ZipFile(JAR) as src:
            overlay.write_bytes(src.read(PREFIX + guest))
        shutil.copyfile(jar, target)
        return stage

    def test_preview_rejects_matching_package_without_required_setting(self):
        config = self.resources / "application.properties"
        config.write_bytes(b"spring.application.name=workbench\n")
        name = PREFIX + config.name
        self.rebuild(add={name: config.read_bytes()}, omit={name})
        self.check(False, self.jar, stage=self.stage(self.jar))

    def test_preview_checks_final_bytes_and_extra_classpath(self):
        stage = self.stage(JAR)
        target = stage / "server/workbench.jar"
        self.check(True, stage=stage)
        injected = stage / "guests/demo/V1999__other.sql"
        injected.parent.mkdir()
        injected.write_bytes(b"SELECT 1;")
        self.check(False, stage=stage)
        injected.unlink()
        settings = stage / "application-demo.properties"
        settings.write_text("spring.flyway.locations=classpath:demo\n")
        self.check(False, stage=stage)
        settings.unlink()
        xml = stage / "application-demo.xml"
        xml.write_text('<!DOCTYPE properties SYSTEM "http://java.sun.com/dtd/properties.dtd">\n'
                       '<properties><entry key="spring.flyway.target">1</entry></properties>\n')
        self.check(False, stage=stage)
        xml.unlink()
        with ZipFile(target, "a") as changed:
            changed.writestr(PREFIX + "static/changed.txt", b"changed")
        self.check(False, stage=stage)

    def test_new_list_cannot_replace_a_previous_script(self):
        name = "db/migration/V1__enable_btree_gist.sql"
        original = record(name, (self.resources / name).read_bytes())
        self.listing.write_text(self.listing.read_text().replace(original, ""))
        self.rebuild(add={PREFIX + name: self.include(name)}, omit={PREFIX + name})
        self.check(False)

    def test_ordinary_addition_and_callback(self):
        files = ["demo/sub/V1998__next.sQl", "db/migration/afterMigrate__example.sql"]
        self.rebuild(add={PREFIX + n: self.include(n) for n in files})
        self.check(True)

    def test_linked_source_with_stale_or_rebuilt_jar(self):
        link = self.resources / "demo/sub"
        actual = self.resources / "outside"
        actual.mkdir()
        try:
            link.symlink_to(actual, target_is_directory=True)
        except OSError:
            self.skipTest("Directory symlinks unavailable")
        name = "demo/sub/V1998__next.sQl"
        (self.resources / name).write_bytes(b"SELECT 1;")
        with self.subTest(artifact="stale"):
            self.check(False, JAR)
        self.rebuild(add={PREFIX + name: self.include(name)})
        with self.subTest(artifact="rebuilt"):
            self.check(False)
        link.unlink()
        actual.rename(link)
        self.check(True)

    def test_missing_location_directory(self):
        self.rebuild(omit={PREFIX + "demo/"})
        self.check(False)

    def test_missing_entry_point(self):
        self.rebuild(omit={PREFIX + "io/github/aiops/workbench/WorkbenchApplication.class"})
        self.check(False)

    def test_unrecognized_name(self):
        name = "demo/v1998__lowercase_prefix.sql"
        self.rebuild(add={PREFIX + name: self.include(name)})
        self.check(False)

    def test_duplicate_version(self):
        name = "demo/V01__same_version.sql"
        self.rebuild(add={PREFIX + name: self.include(name)})
        self.check(False)

    def test_script_configuration(self):
        name = "db/migration/V1__enable_btree_gist.sql.conf"
        body = b"executeInTransaction=false\n"
        (self.resources / name).write_bytes(body)
        self.rebuild(add={PREFIX + name: body})
        self.check(False)

    def test_changed_locations(self):
        name = "application-demo.properties"
        config = self.resources / name
        config.write_bytes(config.read_bytes() + b"\nspring.flyway.locations=classpath:demo\n")
        self.rebuild(add={PREFIX + name: config.read_bytes()}, omit={PREFIX + name})
        self.check(False)

    def with_library(self, name, app=None):
        lib = BytesIO()
        with ZipFile(lib, "w") as nested:
            nested.writestr(name.rsplit("/", 1)[0] + "/", b"")
            nested.writestr(name, b"SELECT 1;")
        index = "BOOT-INF/classpath.idx"
        with ZipFile(JAR) as src:
            cp = src.read(index) + b'- "BOOT-INF/lib/added.jar"\n'
        self.rebuild(add={"BOOT-INF/lib/added.jar": lib.getvalue(), index: cp} | (app or {}), omit={index})

    def test_unrelated_dependency_sql(self):
        self.with_library("org/example/schema.sql")
        self.check(True)

    def test_unapproved_application_and_dependency_sql(self):
        self.with_library("demo/V1999__dependency.sql", {PREFIX + "db/migration/V390__inventory.SQL": b"SELECT 1;"})
        self.check(False)


if __name__ == "__main__":
    unittest.main()
