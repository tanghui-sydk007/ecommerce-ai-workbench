"""原结案证据的顺序、换人和权限交错。只操作临时合成库。"""
import argparse
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import sys
from time import monotonic
from uuid import UUID, uuid4

sys.path.insert(0, str(Path(__file__).resolve().parent))
from us_cases import supply_fixture, CASES, CS, ROOT, TARGET, command, demo, dev, display, evidence, provision, read, services, smoke, toolchain
from us_cases_review import OP, STORE, TASK, permission


class Trial:
    def __init__(self, port, settings):
        self.port = port
        self.cs = settings["WORKBENCH_DEMO_EASTCS"]
        self.op = settings["WORKBENCH_DEMO_EASTOP"]
        self.tenant = settings["SPRING_FLYWAY_PLACEHOLDERS_EAST"]
        self.ledger = {"version": 0, "items": []}
        supply_fixture(port, self.op)
        demo.request(port, self.cs, CASES + "/sync", {})
        self.paths = {k: CASES + "/" + r["item"]["id"] for k, r in self.rows().items()}

    def rows(self):
        return read(self.port, self.cs)

    def act(self, k, action, expected=200):
        data = command(self.rows()[k], action)
        demo.request(self.port, self.cs, self.paths[k], data, expected)
        return data

    def product(self, action, **fields):
        return display.command(self.ledger["version"], action, **fields) | dict(mapping="L-US")

    def write(self, body, expected=200):
        reply = demo.request(self.port, self.op, display.PATH, body, expected)
        if reply:
            self.ledger = reply
            return reply["items"][0]

    def record(self, proof, index=0):
        return self.product("RECORD", targetId=self.ledger["items"][index]["id"], evidence=proof)

    def initial(self):
        for k in ("U1", "U2"):
            self.act(k, "LINK")
            self.act(k, "END")
            self.act(k, "CLOSE", 409)
        for op in ("SPLIT", "VERIFY", "CLOSE"):
            self.act("U2", op)
        self.shipment = self.rows()["U2"]
        self.write(self.product("CREATE", target=TARGET))
        self.write(self.record(evidence("accepted", 1)))
        self.write(self.record(evidence("proof", 15, "32 mm")))
        self.write(self.product("CLOSE", targetId=self.ledger["items"][0]["id"]))
        assert self.rows()["U1"]["picture"]["version"] == 3
        self.closed = self.act("U1", "CLOSE")
        self.pins = [self.closed["pageVersion"]]
        self.check(0)

    def check(self, count, closed=None):
        rows = self.rows()
        first = rows["U1"]
        assert first["reopened"] == count, (first["reopened"], count)
        assert first["closed"] == (count == 0 if closed is None else closed)
        assert rows["U2"] == self.shipment and self.shipment["closed"]
        assert all(r["item"]["ended"] for r in rows.values())


def sequence(t, old, revision_first):
    next_goal = TARGET | dict(revision="B3", operation="next", changedAt="2026-12-24T09:30:00-08:00")
    other = evidence("counter", 15, "35 mm") | dict(receivedAt="2026-12-24T09:35:00-08:00")
    for proof in (evidence("late", 5, "35 mm"), evidence("partial", 19, "35 mm") | dict(coverage="PARTIAL"),
                  evidence("same", 15, "32 mm")):
        t.write(t.record(proof))
        t.check(0)
    for first in (True, False):
        if revision_first == first:
            t.write(t.product("CREATE", target=next_goal))
            if first:
                t.check(0)
        else:
            request = t.record(other)
            t.write(request)
    found = t.ledger["items"][0]["finding"]
    assert found["current"] == "CONFLICT" and found["reopened"] == 1
    reopened = t.rows()["U1"]["reopened"]
    print("先登记新修订" if revision_first else "先登记反证", "商品冲突，甲重开", reopened, flush=True)
    count = 0 if old and revision_first else 1
    t.check(count)
    assert demo.request(t.port, t.op, display.PATH, request)["duplicate"]
    t.write(t.record(other))
    assert t.ledger["duplicate"]
    demo.request(t.port, t.cs, t.paths["U1"], t.closed)
    t.check(count)
    if not old:
        # A second closure relies on a later observation. Do not reopen it for the prior interval.
        t.write(t.record(evidence("new", 38, "32 mm") | dict(observedRevision="B3"), 1))
        t.pins.append(t.act("U1", "CLOSE")["pageVersion"])
        t.write(t.record(evidence("old-proof", 22, "35 mm")))
        t.check(1, True)
        t.write(t.record(evidence("new-back", 42, "35 mm") | dict(observedRevision="B3"), 1))
        t.check(2, False)
        print("重投无重复，旧区间反证未影响第二轮，新回退仅重开第二轮。", flush=True)


def interrupted(t, project, old):
    req = t.record(evidence("late-change", 20, "35 mm"))
    obj = UUID(t.rows()["U1"]["picture"]["id"])
    # Interlock after the product append, before the dependent decision. No guessed sleep.
    lock = f"""
        SELECT pg_advisory_xact_lock(hashtextextended('correction-id/{t.tenant}/{STORE}/{obj}',0));
        DO $$
        BEGIN
            FOR i IN 1..600 LOOP
                IF EXISTS(SELECT FROM pg_stat_activity WHERE datname=current_database()
                    AND pg_backend_pid()=ANY(pg_blocking_pids(pid))) THEN
                    DELETE FROM object_access WHERE workspace='PRODUCT' AND store_id='{STORE}' AND object_id='{TASK}'
                        AND subject_id='{OP}' AND field_name='ORIGINAL' AND operation='READ';
                    IF NOT FOUND THEN RAISE EXCEPTION 'expected grant missing'; END IF;
                    RETURN;
                END IF;
                PERFORM pg_sleep(0.01);
            END LOOP;
            RAISE EXCEPTION 'no waiting request';
        END; $$;
    """
    with ThreadPoolExecutor(max_workers=1) as pool:
        holder = pool.submit(provision, project, t.tenant, OP, lock)
        start = monotonic()
        while True:
            probe = provision(project, t.tenant, OP, """
                SELECT 'held' FROM pg_stat_activity WHERE datname=current_database()
                  AND usename=current_user AND wait_event='PgSleep' AND pid<>pg_backend_pid();
            """)
            if "held" in probe.stdout:
                break
            assert not holder.done() and monotonic() - start < 5
        try:
            t.write(req, 200 if old else 403)
        finally:
            holder.result()
    t.check(0)
    assert t.rows()["U1"]["picture"]["value"] == ("35 mm" if old else "32 mm")
    permission(project, t.tenant, OP, "PRODUCT", TASK, "ORIGINAL", "READ", True)
    demo.request(t.port, t.op, demo.PRODUCT + "claim", dict(requestId=str(uuid4()), revision=1, reason="HANDOFF"))
    t.write(req)
    t.write(req)
    assert t.ledger["duplicate"]
    t.check(0 if old else 1)
    print("等锁撤权，首次登记 HTTP", 200 if old else 403, "恢复重试后甲重开", t.rows()["U1"]["reopened"], flush=True)


def check_persisted(t, project, old, count):
    column = "NULL::bigint" if old else "b.display_version"
    totals = provision(project, t.tenant, CS, f"""
        SELECT 'pins=' || coalesce(string_agg({column}::text, ',' order by c.cycle), '-')
             || '/reopens=' || (SELECT count(*) FROM case_reopening)
             || '/copies=' || (SELECT count(*) FROM case_correction_evidence)
        FROM case_closure_basis b JOIN case_closure c USING (merchant_id,store_id,closure_id);
    """)
    pins = "-" if old else ",".join(map(str, t.pins))
    assert f"pins={pins}/reopens={count}/copies=0" in totals.stdout


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    versions = cli.add_mutually_exclusive_group()
    versions.add_argument("--old", type=Path, help="用返修前的演示成品断言旧缺陷")
    versions.add_argument("--upgrade-from", type=Path, help="先用旧版默认配置创建 V23，再迁移并建立新的临时演示")
    cli.add_argument("--only", choices=("revision", "proof", "revoke"))
    args = cli.parse_args()
    if not __debug__:
        cli.error("请勿禁用断言")
    jar = args.old or ROOT / dev.JAR
    dev.check_jar(jar)
    env = toolchain.environment()
    toolchain.check(env, docker=True, runtime_only=True)
    for name in [args.only] if args.only else ("revision", "proof", "revoke"):
        settings = demo.settings()
        with services.local_project(env, temporary=True) as (project, db):
            assert project.temporary
            if args.upgrade_from:
                dev.check_jar(args.upgrade_from)
                with smoke.running(args.upgrade_from, toolchain.java(env), env | db):
                    current = provision(project, settings["SPRING_FLYWAY_PLACEHOLDERS_EAST"], CS,
                                        "SELECT 'schema=' || max(version::int) FROM flyway_schema_history WHERE success;")
                    assert "schema=23" in current.stdout
            runtime = env | db | settings
            with smoke.running(jar, toolchain.java(env), runtime) as port:
                trial = Trial(port, settings)
                trial.initial()
                if name == "revoke":
                    interrupted(trial, project, bool(args.old))
                else:
                    sequence(trial, bool(args.old), name == "revision")
                rows = trial.rows()
            with smoke.running(jar, toolchain.java(env), runtime) as port:
                assert read(port, trial.cs) == rows
                check_persisted(trial, project, bool(args.old), rows["U1"]["reopened"])
                print(name, "重启后两单历史、沟通及状态不变。", flush=True)


if __name__ == "__main__":
    main()
