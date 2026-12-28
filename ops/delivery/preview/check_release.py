"""Read-only checks for a candidate JAR and a previously approved rollback inventory."""
import argparse
from hashlib import file_digest, sha256
import os
from pathlib import Path, PurePosixPath
import re
import stat
import subprocess
import sys
import tempfile
from zipfile import BadZipFile, ZIP_STORED, ZipFile

sys.path.insert(0, str(Path(__file__).resolve().parents[3] / "tools"))
import toolchain


# Classpath locations used by the application and tools/demo.py, including subdirectories.
SQL_LOCATIONS = ("db/migration/", "demo/")
INITIAL_MIGRATION = "db/migration/V1__enable_btree_gist.sql"
UNSUPPORTED_LAYOUT = ("META-INF/versions/", "META-INF/services/org.flywaydb.")
CLASSES = "BOOT-INF/classes/"
LIB = "BOOT-INF/lib/"
CONFIG = ("application.properties", "application-demo.properties")
CONFIG_PATHS = ("application.", "application-", "config/", "loader.properties", "flyway.conf")
ROLE = "spring.flyway.placeholders.runtimeRole"
# services.connection owns the endpoint and credentials. The application files can
# tune timeouts only. Pass these exact keys to the isolated reader, never DB values.
DATASOURCE_TIMEOUTS = (
    "spring.datasource.hikari.connection-timeout",
    "spring.datasource.hikari.validation-timeout",
    "spring.datasource.hikari.data-source-properties[connectTimeout]",
    "spring.datasource.hikari.data-source-properties[socketTimeout]",
)


def is_script(name):
    return name.startswith(SQL_LOCATIONS) and name.lower().endswith(".sql")


def inventory(lines):
    """Review and store the expected SHA-256 list separately from the candidate."""
    expected = {}
    for line in lines:
        digest, _, name = line.partition("  ")
        path = PurePosixPath(name)
        if (not re.fullmatch("[a-f0-9]{64}", digest) or not path.parts or path.is_absolute()
                or ".." in path.parts or path.as_posix() != name or "\\" in name or ":" in name
                or name in expected):
            raise ValueError("Invalid or duplicate inventory entry")
        expected[name] = digest
    if not expected:
        raise ValueError("Empty inventory")
    return expected


def digest(stream):
    return file_digest(stream, "sha256").hexdigest()


def checked_path(root, name):
    # The old release may link to a sibling runtime inside the same installation.
    path = (root / name).resolve(strict=True)
    if not path.is_relative_to(root) or not path.is_file():
        raise ValueError("Expected a regular file inside the release root")
    return path


def verify_rollback(root, approved, nested=(), *, executable=()):
    """Only follow files pinned by a trusted parent, including all its checksum lists."""
    root = root.resolve(strict=True)
    expected = inventory(approved.read_text(encoding="utf-8").splitlines())
    if not set(nested).issubset(expected):
        raise ValueError("Unapproved nested inventory")
    required = set(executable)
    pending = list(expected.items())
    while pending:
        name, checksum = pending.pop()
        path = checked_path(root, name)
        with path.open("rb") as source:
            if digest(source) != checksum:
                raise ValueError("Rollback file changed")
            if name.endswith(".sha256") or name in nested:
                source.seek(0)
                items = inventory(source.read().decode("utf-8").splitlines())
                # Child names follow the logical inventory location, even with a shared runtime.
                parent = PurePosixPath(name).parent
                pending.extend(((parent / item).as_posix(), value) for item, value in items.items())
            elif name in required:
                if not os.access(path, os.X_OK):
                    raise ValueError("Rollback program cannot run")
                required.remove(name)
    if required:
        raise ValueError("Unlisted rollback program")


def schema_inventory(approved):
    expected = inventory(approved.read_text(encoding="utf-8").splitlines())
    if not all(is_script(name) for name in expected):
        raise ValueError("Unexpected SQL inventory entry")
    if not all(any(name.startswith(part) for name in expected) for part in SQL_LOCATIONS):
        raise ValueError("Missing migration or permission inventory")
    return expected


def regular_files(root):
    """Walk the actual build input. Never silently skip a link or an unreadable directory."""
    root = root.absolute()
    for directory in (*reversed(root.parents), root):
        if not stat.S_ISDIR(directory.lstat().st_mode) or directory.is_junction():
            raise ValueError("Linked or invalid input directory")
    pending = [root]
    while pending:
        for path in pending.pop().iterdir():
            mode = path.lstat().st_mode
            if stat.S_ISDIR(mode) and not path.is_junction():
                pending.append(path)
            elif stat.S_ISREG(mode):
                yield path.relative_to(root).as_posix(), path
            else:
                raise ValueError("Unsupported resource link or special file")


def source_inventory(resources):
    files = {}
    for name, path in regular_files(resources):
        if name.startswith(UNSUPPORTED_LAYOUT):
            raise ValueError("Unsupported resource layout")
        if name.startswith(CONFIG_PATHS) and name not in CONFIG:
            raise ValueError("Unsupported configuration source")
        if name.startswith(SQL_LOCATIONS):
            if not is_script(name):
                raise ValueError("Unsupported migration resource or script configuration")
            with path.open("rb") as stream:
                files[name] = digest(stream)
    if not all(any(name.startswith(root) for name in files) for root in SQL_LOCATIONS):
        raise ValueError("Incomplete migration resources")
    return files


def check_working_directory(root):
    # Boot also searches the launch directory and its config/ subtree.
    for entry in root.iterdir():
        name = entry.name.lower()
        if (name in {"loader.properties", "flyway.conf", "config"}
                or re.fullmatch(r"application(?:-.+)?\.(?:properties|xml|ya?ml)", name)):
            raise ValueError("External launch configuration is not supported")


def check_settings(name, data):
    """Check the project's simple properties format before a build can use any services."""
    # Do not guess how escapes, continuations or multi-document settings will bind.
    seen = set()
    for raw in re.split(r"\r\n?|\n", data.decode("utf-8")):
        line = raw.lstrip(" \t\f")
        if line.startswith(("#---", "!---")):
            raise ValueError("Unsupported multi-document configuration")
        if not line or line.startswith(("#", "!")):
            continue
        entry = re.fullmatch(r"([a-zA-Z0-9._\[\]-]+)[ \t\f]*[=:][ \t\f]*(.*)", line)
        if not entry or "\\" in line:
            raise ValueError("Unsupported application configuration syntax")
        key, value = entry.groups()
        normalized = re.sub("[^a-z0-9]", "", key.lower())
        if normalized.startswith("springdatasource") and key not in DATASOURCE_TIMEOUTS:
            raise ValueError("Data source must come from the launcher")
        if normalized.startswith(("springconfig", "springprofiles", "springsqlinit", "springautoconfigureexclude")):
            raise ValueError("Unsupported configuration override")
        if not normalized.startswith("springflyway"):
            continue
        if key in seen or not (
                (name == CONFIG[0] and key == ROLE and value == "${spring.datasource.username}")
                or (name == CONFIG[1] and key == "spring.flyway.out-of-order" and value == "true")):
            raise ValueError("Unexpected Flyway configuration")
        seen.add(key)
    if name == CONFIG[0] and ROLE not in seen:
        raise ValueError("Missing required Flyway runtimeRole in application.properties")


def check_sources(resources):
    scripts = source_inventory(resources)
    if INITIAL_MIGRATION not in scripts:
        raise ValueError("Missing initial migration")
    for name in CONFIG:
        check_settings(name, (resources / name).read_bytes())
    return scripts


def check_packaged_settings(archive, resources=None):
    names = archive.namelist()
    for name in CONFIG:
        if names.count(CLASSES + name) != 1:
            raise ValueError("Missing or duplicate application configuration")
        data = archive.read(CLASSES + name)
        check_settings(name, data)
        if resources is not None and data != (resources / name).read_bytes():
            raise ValueError("Configuration changed")


def check_library(library, filename):
    # No SQL, script metadata or Java migrations from a second classpath root.
    for item in library.infolist():
        name = re.sub(r"^META-INF/versions/[0-9]+/", "", item.filename)
        if not item.is_dir() and name.startswith(SQL_LOCATIONS + CONFIG_PATHS):
            raise ValueError("Unexpected migration resource in dependency")
        if name.startswith("META-INF/services/org.flywaydb.") and filename not in RESOLVER:
            raise ValueError("Additional Flyway provider")


def check_dependency(archive, entry):
    try:
        with archive.open(entry) as stream, ZipFile(stream) as library:
            check_library(library, entry.filename[len(LIB):])
    except BadZipFile as exc:
        raise ValueError("Unreadable dependency") from exc


def check_files(archive, expected):
    """Only the file comparison. A successful delivery also needs the Boot/Flyway check."""
    seen = set()
    for entry in archive.infolist():
        if entry.is_dir():
            continue
        if entry.filename.startswith(LIB):
            check_dependency(archive, entry)
            continue
        if entry.filename.startswith(SQL_LOCATIONS):
            raise ValueError("Unexpected resource at JAR root")
        name = entry.filename.removeprefix(CLASSES)
        if not name.startswith(SQL_LOCATIONS):
            continue
        if name in seen or name not in expected:
            raise ValueError("Unexpected migration entry")
        with archive.open(entry) as source:
            if digest(source) != expected[name]:
                raise ValueError("Packaged SQL changed")
        seen.add(name)
    if seen != expected.keys():
        raise ValueError("Packaged SQL incomplete")


# Only these three reviewed components can run in the offline reader. No application
# classes or candidate-supplied service providers enter its Java class path.
LOADER = "org/springframework/boot/loader/"
LOADER_HASH = "022188dc73cb1068cd432f12ea4c4869439c63066c434de746c786e187657ac7"
RESOLVER = {
    "flyway-core-12.11.0.jar": "34c9696e6fd4ebae87ba36e021fa491dfcb853c72e8dbe3e4177da22a1e9eacc",
    "flyway-database-postgresql-12.11.0.jar": "38836ae3d6851869e7235d5e2093c0eb4c45b97507b625de5cc38701f56a0439",
}


def reader_libraries(archive, tmp):
    loader = sha256()
    with ZipFile(tmp / "loader.jar", "w") as out:
        for name in sorted(archive.namelist()):
            if name.startswith(LOADER) and name.endswith(".class"):
                data = archive.read(name)
                loader.update(name.encode() + b"\0" + sha256(data).digest())
                out.writestr(name, data)
    if loader.hexdigest() != LOADER_HASH:
        raise ValueError("Unreviewed Spring Boot loader")
    resolver_libraries(tmp, lambda name: archive.read(LIB + name))


def resolver_libraries(tmp, read):
    for name, expected in RESOLVER.items():
        data = read(name)
        if sha256(data).hexdigest() != expected:
            raise ValueError("Unreviewed Flyway library")
        (tmp / name).write_bytes(data)


def check_layout(archive):
    names = set(archive.namelist())
    required = {CLASSES, CLASSES + "static/index.html", CLASSES + "io/github/aiops/workbench/WorkbenchApplication.class",
                CLASSES + INITIAL_MIGRATION,
                *(CLASSES + loc for loc in SQL_LOCATIONS),
                *(LIB + name for name in RESOLVER), "META-INF/MANIFEST.MF", "BOOT-INF/classpath.idx"}
    if not required <= names or len(names) != len(archive.infolist()):
        raise ValueError("Incomplete or ambiguous Spring Boot archive")
    libs = set()
    for entry in archive.infolist():
        if entry.is_dir():
            continue
        name = entry.filename
        if name.startswith(LIB):
            if not re.fullmatch(r"BOOT-INF/lib/[^/]+\.jar", name) or entry.compress_type != ZIP_STORED:
                raise ValueError("Unsupported Boot dependency layout")
            libs.add(f'- "{name}"')
        elif name.removeprefix(CLASSES).startswith(CONFIG_PATHS):
            if name not in {CLASSES + item for item in CONFIG}:
                raise ValueError("Unsupported configuration source")
        elif name.removeprefix(CLASSES).startswith(UNSUPPORTED_LAYOUT):
            raise ValueError("Unsupported resource layout")
    index = archive.read("BOOT-INF/classpath.idx").decode().splitlines()
    if sorted(index) != sorted(libs):
        raise ValueError("Unconfirmed Boot classpath")


def jdk_tools(java=None):
    """Respect the project JDK even when delivery tests run outside tools/dev.py."""
    if java is None:
        java = toolchain.java(toolchain.environment())
    return java, Path(java).with_name("javac.exe" if os.name == "nt" else "javac")


def check_runtime(tmp, target, expected, java, *, packaged, guests=None):
    # Only the verified libraries in tmp enter the reader classpath, never application code.
    reader = Path(__file__).resolve().with_name("MigrationInventory.java")
    sources = [reader]
    if packaged:
        sources.append(reader.with_name("BootInventory.java"))
    env = {k: v for k, v in os.environ.items() if k.upper() in
           {"PATH", "SYSTEMROOT", "TEMP", "TMP", "TMPDIR", "LANG", "LC_ALL"}}
    java, compiler = jdk_tools(java)
    compiled = subprocess.run([compiler, "-proc:none", "-cp", "*", "-d", ".", *sources],
                              cwd=tmp, env=env, capture_output=True, timeout=45)
    if compiled.returncode:
        raise ValueError("Cannot compile offline inventory reader with JDK 21")
    args = [java, "-Dpreview.datasourceTimeouts=" + ",".join(DATASOURCE_TIMEOUTS),
            "-cp", "." + os.pathsep + "*", sources[-1].stem, target.absolute(),
            *("classpath:" + loc.rstrip("/") for loc in SQL_LOCATIONS)]
    if guests is not None:
        args.append(guests.absolute())
    result = subprocess.run(args, cwd=tmp, env=env, capture_output=True, timeout=45)
    if result.returncode:
        raise ValueError("Cannot resolve migrations with Flyway")
    core, demo, rest = result.stdout.decode().replace("\r\n", "\n").split("END\n")
    standard = {n: d for n, d in expected.items() if n.startswith(SQL_LOCATIONS[0])}
    if rest or inventory(core.splitlines()) != standard or inventory(demo.splitlines()) != expected:
        raise ValueError("Flyway and resource inventories differ")


def verify_compiled(resources, classes, classpath, before, java=None):
    """Verify exactly the directory and dependency paths passed to the incremental JVM."""
    paths = [Path(name) for name in classpath.split(os.pathsep)]
    if (paths[0] != classes or check_sources(resources) != before or check_sources(classes) != before
            or any((classes / name).read_bytes() != (resources / name).read_bytes() for name in CONFIG)):
        raise ValueError("Incremental resources differ from source. Run tools/dev.py build before retrying.")
    libraries = {}
    for path in paths[1:]:
        if not path.is_absolute() or not path.is_file() or path.suffix != ".jar" or path.name in libraries:
            raise ValueError("Unsupported incremental classpath")
        with ZipFile(path) as library:
            check_library(library, path.name)
        libraries[path.name] = path
    if not RESOLVER.keys() <= libraries.keys():
        raise ValueError("Missing Flyway libraries on incremental classpath")
    with tempfile.TemporaryDirectory() as tmp:
        resolver_libraries(Path(tmp), lambda name: libraries[name].read_bytes())
        check_runtime(tmp, classes, before, java, packaged=False)


# SHA-256 of the sorted "sha256  path\n" records for the two properties files and
# both SQL locations at merged PR #31, 414731103ab3dc1fda469b84e92cb3edb2ff16a4.
DISPLAY_31 = "c70e6e78e426b6162155ad9afb3bd24cc2bb2a6538c017581e87e932728b0c0f"


def display_inventory(archive):
    """Only validation/display.py --baseline can select this fixed historical reference."""
    files = {}
    for path in archive.namelist():
        name = path.removeprefix(CLASSES)
        if path.startswith(CLASSES) and (is_script(name) or name in CONFIG):
            files[name] = sha256(archive.read(path)).hexdigest()
    records = "".join(f"{files[name]}  {name}\n" for name in sorted(files))
    if sha256(records.encode()).hexdigest() != DISPLAY_31:
        raise ValueError("Expected the migration and configuration inventory of PR #31")
    return {name: value for name, value in files.items() if is_script(name)}


def verify_contents(archive, jar, expected, java, guests):
    check_layout(archive)
    check_files(archive, expected)
    with tempfile.TemporaryDirectory() as tmp:
        reader_libraries(archive, Path(tmp))
        check_runtime(tmp, jar, expected, java, packaged=True, guests=guests)


def verify_build(resources, jar, expected, *, java=None, guests=None):
    if not stat.S_ISREG(jar.lstat().st_mode):
        raise ValueError("A regular packaged JAR is required")
    with ZipFile(jar) as archive:
        check_packaged_settings(archive, resources)
        verify_contents(archive, jar, expected, java, guests)


def verify_display_baseline(jar, java=None):
    if not stat.S_ISREG(jar.lstat().st_mode):
        raise ValueError("A regular packaged JAR is required")
    with ZipFile(jar) as archive:
        check_packaged_settings(archive)
        verify_contents(archive, jar, display_inventory(archive), java, None)


def approved_sources(resources, approved, previous=None):
    """A build match cannot substitute for a separately approved inventory."""
    expected = schema_inventory(approved)
    if previous is not None and not schema_inventory(previous).items() <= expected.items():
        raise ValueError("Previous SQL removed or changed")
    if source_inventory(resources) != expected:
        raise ValueError("SQL source set changed")
    return expected


def verify_schema(resources, jar, approved, *, previous=None):
    verify_build(resources, jar, approved_sources(resources, approved, previous))


def verify_preview(resources, built, stage, approved, previous):
    """Last assembly step, before publishing the staging directory."""
    final = stage / "server/workbench.jar"
    if any(p.is_symlink() or p.is_junction() for p in (built, stage, final.parent, final)):
        raise ValueError("Unexpected link in preview package")
    check_working_directory(stage)
    if not all(stat.S_ISREG(p.lstat().st_mode) for p in (built, final)):
        raise ValueError("Regular build and preview artifacts required")
    with built.open("rb") as original, final.open("rb") as packaged:
        if digest(original) != digest(packaged):
            raise ValueError("Preview is not the checked standard build")
    guests = list(regular_files(stage / "guests"))
    if not guests or any(not re.fullmatch(r"io/github/aiops/workbench/demo/[^/]+\.class", name)
                         for name, _ in guests):
        raise ValueError("Unconfirmed preview classpath")
    verify_build(resources, final, approved_sources(resources, approved, previous), guests=stage / "guests")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    checks = parser.add_subparsers(dest="mode", required=True)
    schema = checks.add_parser("schema")
    schema.add_argument("resources", type=Path)
    schema.add_argument("jar", type=Path)
    schema.add_argument("approved", type=Path)
    schema.add_argument("--previous", type=Path, help="Also require every previous SQL file unchanged")
    preview = checks.add_parser("preview")
    preview.add_argument("resources", type=Path)
    preview.add_argument("built", type=Path)
    preview.add_argument("stage", type=Path)
    preview.add_argument("approved", type=Path)
    preview.add_argument("--previous", type=Path, required=True)
    rollback = checks.add_parser("rollback")
    rollback.add_argument("root", type=Path)
    rollback.add_argument("approved", type=Path)
    rollback.add_argument("--nested", action="append", default=[])
    rollback.add_argument("--executable", action="append", default=[], help="Required program relative to root")
    args = parser.parse_args()
    try:
        if args.mode == "schema":
            verify_schema(args.resources, args.jar, args.approved, previous=args.previous)
        elif args.mode == "preview":
            verify_preview(args.resources, args.built, args.stage, args.approved, args.previous)
        else:
            verify_rollback(args.root, args.approved, args.nested, executable=args.executable)
    except (OSError, ValueError, RuntimeError, BadZipFile, subprocess.SubprocessError) as exc:
        parser.exit(1, f"{args.mode} check failed ({type(exc).__name__})\n")
    print(f"{args.mode} inventory verified")


if __name__ == "__main__":
    main()
