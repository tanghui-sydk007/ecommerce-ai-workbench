"""Read-only checks for a candidate JAR and a previously approved rollback inventory."""
import argparse
from hashlib import file_digest
import os
from pathlib import Path, PurePosixPath
import re
from zipfile import BadZipFile, ZipFile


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
    if not all(any(name.startswith(part + "/") for name in expected) for part in ("db/migration", "demo")):
        raise ValueError("Missing migration or permission inventory")
    return expected


def verify_schema(resources, jar, approved, *, previous=None):
    """Check migration AND demo permission scripts, without touching a database."""
    root = resources.resolve(strict=True)
    expected = schema_inventory(approved)
    if previous is not None and not schema_inventory(previous).items() <= expected.items():
        raise ValueError("Previous SQL removed or changed")
    paths = {file.relative_to(root).as_posix() for file in root.rglob("*.sql")}
    if paths != expected.keys():
        raise ValueError("SQL source set changed")
    for name, checksum in expected.items():
        with checked_path(root, name).open("rb") as source:
            if digest(source) != checksum:
                raise ValueError("SQL source changed")
    prefix = "BOOT-INF/classes/"
    seen = set()
    with ZipFile(jar) as archive:
        for entry in archive.infolist():
            if not entry.filename.startswith(prefix) or not entry.filename.endswith(".sql"):
                continue
            name = entry.filename.removeprefix(prefix)
            if name in seen or name not in expected:
                raise ValueError("Unexpected SQL entry")
            with archive.open(entry) as source:
                if digest(source) != expected[name]:
                    raise ValueError("Packaged SQL changed")
            seen.add(name)
    if seen != paths:
        raise ValueError("Packaged SQL incomplete")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    checks = parser.add_subparsers(dest="mode", required=True)
    schema = checks.add_parser("schema")
    schema.add_argument("resources", type=Path)
    schema.add_argument("jar", type=Path)
    schema.add_argument("approved", type=Path)
    schema.add_argument("--previous", type=Path, help="Also require every previous SQL file unchanged")
    rollback = checks.add_parser("rollback")
    rollback.add_argument("root", type=Path)
    rollback.add_argument("approved", type=Path)
    rollback.add_argument("--nested", action="append", default=[])
    rollback.add_argument("--executable", action="append", default=[], help="Required program relative to root")
    args = parser.parse_args()
    try:
        if args.mode == "schema":
            verify_schema(args.resources, args.jar, args.approved, previous=args.previous)
        else:
            verify_rollback(args.root, args.approved, args.nested, executable=args.executable)
    except (OSError, ValueError, RuntimeError, BadZipFile) as exc:
        parser.exit(1, f"{args.mode} check failed ({type(exc).__name__})\n")
    print(f"{args.mode} inventory verified")


if __name__ == "__main__":
    main()
