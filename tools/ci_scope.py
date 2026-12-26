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


class Scope(NamedTuple):
    scope: str
    run_windows: bool
    run_trial: bool


def changed_paths(base: str, head: str = "HEAD", *, cwd=None) -> set[str] | None:
    """None denotes an unavailable comparison. Renames must include the old path."""
    if not re.fullmatch("[0-9a-f]{40}", base) or base == "0" * 40:
        return None
    args = ["git", "--no-replace-objects", "diff", "--no-ext-diff", "--no-textconv",
            "--ignore-submodules=none", "--name-only", "--no-renames", "-z", base, head, "--"]
    try:
        data = subprocess.check_output(args, cwd=cwd, stderr=subprocess.DEVNULL)
    except subprocess.CalledProcessError:
        return None
    return {os.fsdecode(name) for name in data.split(b"\0") if name}


def select(paths: set[str] | None, target: str, *, trial_present: bool = False) -> Scope:
    if not paths:
        return Scope("full", True, trial_present)
    if all(p.endswith(".md") and ("/" not in p or p.startswith("docs/")) for p in paths):
        return Scope("docs", False, False)
    windows = (target != "develop" or bool(paths & WINDOWS_FILES)
               or any(p.startswith(("tools/", "backend/.mvn/wrapper/")) for p in paths))
    browser = bool(paths & TRIAL) or (trial_present and bool(paths & TRIAL_RUNNERS))
    return Scope("full", windows, browser)


if __name__ == "__main__":
    route = select(changed_paths(os.getenv("BASE_SHA", "")), os.getenv("TARGET_BRANCH", ""),
                   trial_present=any(Path(p).exists() for p in TRIAL))
    print("scope=" + route.scope)
    print("run_windows=" + str(route.run_windows).lower())
    print("run_trial=" + str(route.run_trial).lower())
