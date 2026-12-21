"""#15 日店合成来信、证据和接手。只在一次性演示库运行。"""

import argparse
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import sys
import tempfile
from time import perf_counter
from uuid import UUID, uuid4

sys.path.insert(0, str(Path(__file__).resolve().parent))
from collaboration import ROOT, button, demo, dev, expect, login, services, smoke, sync_playwright, toolchain


def baseline(port, cs):
    # 同一合成源的工单、来源重放和原链接。仅在 #31 的构建上运行。
    assert demo.request(port, cs)["actor"] == "cs"
    for path, body in [
        ("cases", None), ("cases/sync", {}), ("cases/sync", {}),
        ("cases/00000000-0000-0000-0000-000000000101", None),
    ]:
        try:
            demo.request(port, cs, path, body)
        except RuntimeError as e:
            if "实际 HTTP 403" not in str(e):
                raise
            print(e, flush=True)
        else:
            raise AssertionError("基线已有实现，请比较业务结果")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--baseline", action="store_true")
    parser.add_argument("--chromium")
    args = parser.parse_args()
    env = toolchain.environment()
    jar = ROOT / dev.JAR
    dev.check_jar(jar)
    toolchain.check(env, docker=True, runtime_only=True)
    settings = demo.settings()
    users = {key: settings["WORKBENCH_DEMO_" + key] for key in demo.USERS}
    with services.local_project(env, temporary=True) as (project, db):
        assert project.temporary
        runtime = env | db | settings
        with smoke.running(jar, toolchain.java(env), runtime) as port:
            if args.baseline:
                baseline(port, users["EASTCS"])
                return
            check(port, users, project, settings, args.chromium)
        with smoke.running(jar, toolchain.java(env), runtime) as port:
            restart(port, users)


if __name__ == "__main__":
    if not __debug__:
        sys.exit("请勿禁用断言")
    main()
