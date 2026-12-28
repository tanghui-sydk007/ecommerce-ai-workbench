"""Derive the CI route from Git trees, independent of reported job results."""
import os
from pathlib import Path
import re
import subprocess
from typing import NamedTuple

TRIAL = {"review/trial-cost.html", "validation/trial_cost.py"}
TRIAL_RUNNERS = {"tools/ci_trial.py", "tools/ci_scope.py", ".github/workflows/ci.yml"}
WINDOWS_FILES = {
    "backend/mvnw", "backend/mvnw.cmd", "backend/pom.xml",
    "frontend/package.json", "frontend/package-lock.json", ".github/workflows/ci.yml",
}


class Changes(NamedTuple):
    paths: set[str]
    regular: bool  # Only additions/modifications of ordinary files can skip application checks.


class Scope(NamedTuple):
    scope: str
    run_windows: bool
    run_trial: bool
    run_prototype: bool


def changes(base: str, head: str = "HEAD", *, cwd=None) -> Changes | None:
    """None denotes an unavailable comparison. Renames must include the old path."""
    if not re.fullmatch("[0-9a-f]{40}", base) or base == "0" * 40:
        return None
    args = ["git", "--no-replace-objects", "diff", "--no-ext-diff", "--no-textconv",
            "--ignore-submodules=none", "--raw", "--no-renames", "-z", base, head, "--"]
    try:
        data = subprocess.check_output(args, cwd=cwd, stderr=subprocess.DEVNULL)
    except subprocess.CalledProcessError:
        return None
    fields = data.split(b"\0")
    if fields.pop() or len(fields) % 2:
        return None
    paths = set()
    regular = True
    for header, name in zip(fields[::2], fields[1::2]):
        if not re.fullmatch(rb":(?:000000|100644) 100644 [0-9a-f]+ [0-9a-f]+ [AM]", header):
            regular = False
        paths.add(os.fsdecode(name))
    return Changes(paths, regular)


def documentation(path: str) -> bool:
    return path.endswith(".md") and (
        "/" not in path or path.startswith(("docs/", ".agents/skills/"))
    )


def prototype(path: str) -> bool:
    return path == "prototype/fit.test.cjs" or (
        path.startswith("prototype/") and path.endswith((".html", ".css", ".js", ".png"))
    )


def select(paths: set[str] | None, target: str, *, regular=True, trial_present=False) -> Scope:
    if not paths:
        return Scope("full", True, trial_present, True)
    if regular and target == "develop":
        if all(map(documentation, paths)):
            return Scope("docs", False, False, False)
        if all(map(prototype, paths)):
            return Scope("prototype", False, False, True)

    windows = (target != "develop" or bool(paths & WINDOWS_FILES)
               or any(p.startswith(("tools/", "backend/.mvn/wrapper/")) for p in paths))
    browser = bool(paths & TRIAL) or (trial_present and bool(paths & TRIAL_RUNNERS))
    run_prototype = any(p.startswith("prototype/") for p in paths) or bool(paths & {
        "frontend/package.json", "frontend/package-lock.json", "tools/ci_scope.py", ".github/workflows/ci.yml",
    })
    return Scope("full", windows, browser, run_prototype)


if __name__ == "__main__":
    diff = changes(os.getenv("BASE_SHA", ""))
    route = select(diff.paths if diff else None, os.getenv("TARGET_BRANCH", ""),
                   regular=bool(diff and diff.regular), trial_present=any(Path(p).exists() for p in TRIAL))
    print("scope=" + route.scope)
    print("run_windows=" + str(route.run_windows).lower())
    print("run_trial=" + str(route.run_trial).lower())
    print("run_prototype=" + str(route.run_prototype).lower())
