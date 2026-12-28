"""在一次性合成库里让撤权先于等待中的写入生效。"""

import argparse
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import sys
from time import monotonic
from uuid import UUID

sys.path.insert(0, str(Path(__file__).resolve().parent))
from us_cases import supply_fixture, CASES, CS, ROOT, command, demo, dev, provision, read, services, smoke, toolchain
from us_cases_review import STORE, permission


def during_wait(project, tenant, port, cs, row, action, expected):
    obj = UUID(row["item"]["id"])
    path = CASES + "/" + str(obj)
    req = command(row, action)
    if action == "CLOSE":
        lock = f"SELECT pg_advisory_xact_lock(hashtextextended('case-closure/{tenant}/{STORE}/{obj}',0));"
    else:
        lock = f"SELECT revision FROM assignment WHERE store_id='{STORE}' AND workspace='CASE' AND object_id='{obj}' FOR UPDATE;"
    # Only release the held lock after observing a blocked session. No wall-clock guess about HTTP arrival.
    with ThreadPoolExecutor(max_workers=1) as pool:
        holder = pool.submit(provision, project, tenant, CS, f"""
            {lock}
            DO $$
            BEGIN
                FOR i IN 1..600 LOOP
                    IF EXISTS(SELECT FROM pg_stat_activity WHERE datname=current_database()
                       AND pg_backend_pid()=ANY(pg_blocking_pids(pid))) THEN
                        DELETE FROM object_access WHERE workspace='CASE' AND store_id='{STORE}'
                          AND object_id='{obj}' AND subject_id='{CS}' AND field_name='ORIGINAL' AND operation='EDIT';
                        IF NOT FOUND THEN RAISE EXCEPTION 'expected grant missing'; END IF;
                        RETURN;
                    END IF;
                    PERFORM pg_sleep(0.01);
                END LOOP;
                RAISE EXCEPTION 'no waiting request';
            END; $$;
        """)
        start = monotonic()
        while True:
            probe = provision(project, tenant, CS, """
                SELECT 'held' FROM pg_stat_activity WHERE datname=current_database()
                  AND usename=current_user AND wait_event='PgSleep' AND pid<>pg_backend_pid();
            """)
            if "held" in probe.stdout:
                break
            assert not holder.done() and monotonic() - start < 5
        try:
            demo.request(port, cs, path, req, expected)
        finally:
            holder.result()
    now = read(port, cs)[row["item"]["order"]]
    assert now["closed"] == (expected == 200)
    assert now["assignment"] == row["assignment"]
    print("等待期间撤回编辑权", action, expected, "已结案", now["closed"],
          "分派版号变化", now["assignment"] - row["assignment"], flush=True)
    permission(project, tenant, CS, "CASE", obj, "ORIGINAL", "EDIT", True)
    restored = read(port, cs)[row["item"]["order"]]
    if expected == 403:
        assert not now["editable"] and restored == row
        demo.request(port, cs, path, req)
    first = read(port, cs)[row["item"]["order"]]
    demo.request(port, cs, path, req)
    saved = read(port, cs)[row["item"]["order"]]
    assert saved == first
    if action == "CLOSE":
        assert saved["closed"] and len(saved["history"]) == 1
    else:
        assert saved["item"]["mine"] and saved["assignment"] == row["assignment"] + 1
    print("恢复编辑后同键办理并重试，回读只推进一次", action, flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--old", type=Path, help="复现旧成品等待结案锁期间撤回原文编辑权仍写入")
    args = parser.parse_args()
    if not __debug__:
        parser.error("请勿禁用 Python 断言")
    env = toolchain.environment()
    toolchain.check(env, docker=True, runtime_only=True)
    settings = demo.settings()
    tenant = settings["SPRING_FLYWAY_PLACEHOLDERS_EAST"]
    cs = settings["WORKBENCH_DEMO_EASTCS"]
    jar = args.old or ROOT / dev.JAR
    dev.check_jar(jar)
    with services.local_project(env, temporary=True) as (project, db), smoke.running(
            jar, toolchain.java(env), env | db | settings) as port:
        if not args.old:
            supply_fixture(port, settings["WORKBENCH_DEMO_EASTOP"])
        demo.request(port, cs, CASES + "/sync", {})
        rows = read(port, cs)
        u1, u2 = rows["U1"], rows["U2"]
        for op in ("LINK", "SPLIT", "VERIFY", "END"):
            demo.request(port, cs, CASES + "/" + u2["item"]["id"], command(read(port, cs)["U2"], op))
        closing = read(port, cs)["U2"]
        assert closing["canClose"]
        during_wait(project, tenant, port, cs, closing, "CLOSE", 200 if args.old else 403)
        if not args.old:  # The previous US inbox had no CLAIM operation.
            obj = UUID(u1["item"]["id"])
            for grant in (False, True):
                permission(project, tenant, CS, "CASE", obj, "ORIGINAL", "READ", grant)
            vacant = read(port, cs)["U1"]
            assert vacant["item"]["canClaim"]
            during_wait(project, tenant, port, cs, vacant, "CLAIM", 403)


if __name__ == "__main__":
    main()
