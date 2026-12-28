"""Explicit offline checks against a real tools/dev.py build. No application or database."""
from hashlib import sha256
from io import BytesIO
from pathlib import Path
import shutil
import subprocess
import sys
from tempfile import TemporaryDirectory
import unittest
from zipfile import ZipFile

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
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

    def check(self, ok, jar=None):
        result = subprocess.run([sys.executable, "-I", "-B", HERE / "check_release.py", "schema",
                                 self.resources, jar or self.jar, self.listing, "--previous", self.old],
                                capture_output=True, text=True, timeout=60)
        self.assertEqual(result.returncode, 0 if ok else 1, result.stderr)
        if not ok:
            self.assertIn("schema check failed", result.stderr)
            self.assertNotIn(str(self.resources), result.stderr)

    def test_standard(self):
        self.check(True, JAR)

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

    def test_unapproved_application_and_dependency_sql(self):
        lib = BytesIO()
        with ZipFile(lib, "w") as nested:
            nested.writestr("demo/", b"")
            nested.writestr("demo/V1999__dependency.sql", b"SELECT 1;")
        index = "BOOT-INF/classpath.idx"
        with ZipFile(JAR) as src:
            cp = src.read(index) + b'- "BOOT-INF/lib/added.jar"\n'
        self.rebuild(add={PREFIX + "db/migration/V390__inventory.SQL": b"SELECT 1;",
                          "BOOT-INF/lib/added.jar": lib.getvalue(), index: cp}, omit={index})
        self.check(False)


if __name__ == "__main__":
    unittest.main()
