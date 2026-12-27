"""Read-only checks for a candidate JAR and a previously approved rollback inventory."""
import argparse
from hashlib import file_digest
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


def verify_rollback(root, approved, nested=()):
    """Follow only explicitly named inventories covered by the approved outer inventory."""
    root = root.resolve(strict=True)
    expected = inventory(approved.read_text(encoding="utf-8").splitlines())
    if not set(nested).issubset(expected):
        raise ValueError("Unapproved nested inventory")
    for name, checksum in expected.items():
        with checked_path(root, name).open("rb") as source:
            if digest(source) != checksum:
                raise ValueError("Rollback file changed")
            if name not in nested:
                continue
            source.seek(0)
            items = inventory(source.read().decode("utf-8").splitlines())
        for item, required in items.items():
            # Resolve relative to the logical manifest location, including shared runtime links.
            relative = PurePosixPath(name).parent / item
            with checked_path(root, relative).open("rb") as source:
                if digest(source) != required:
                    raise ValueError("Rollback dependency changed")


def verify_schema(resources, jar, approved):
    """Check migration AND demo permission scripts, without touching a database."""
    root = resources.resolve(strict=True)
    expected = inventory(approved.read_text(encoding="utf-8").splitlines())
    if not all(any(name.startswith(part + "/") for name in expected) for part in ("db/migration", "demo")):
        raise ValueError("Missing migration or permission inventory")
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
    rollback = checks.add_parser("rollback")
    rollback.add_argument("root", type=Path)
    rollback.add_argument("approved", type=Path)
    rollback.add_argument("--nested", action="append", default=[])
    args = parser.parse_args()
    try:
        if args.mode == "schema":
            verify_schema(args.resources, args.jar, args.approved)
        else:
            verify_rollback(args.root, args.approved, args.nested)
    except (OSError, ValueError, RuntimeError, BadZipFile) as exc:
        parser.exit(1, f"{args.mode} check failed ({type(exc).__name__})\n")
    print(f"{args.mode} inventory verified")


if __name__ == "__main__":
    main()
