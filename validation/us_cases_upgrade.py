"""#100 带已办结工单升级、同刻来源更正和接手。每个场景单独启动一次性合成库。"""
import argparse
from pathlib import Path
import sys
from uuid import UUID

sys.path.insert(0, str(Path(__file__).resolve().parent))
from us_cases import CS, ROOT, TARGET, command, demo, dev, evidence, provision, read, services, smoke, toolchain
from us_cases_basis import Trial
from us_cases_review import OP, permission


def handoff(t, project, old):
    row = t.rows()["U1"]
    obj = UUID(row["item"]["id"])
    for field in ("SUMMARY", "ORIGINAL"):
        for action in ("READ", "EDIT"):
            permission(project, t.tenant, OP, "CASE", obj, field, action, True)
    peer = read(t.port, t.op)
    assert list(peer) == ["U1"] and not peer["U1"]["item"]["canClaim"]
    permission(project, t.tenant, CS, "CASE", obj, "ORIGINAL", "EDIT", False)
    own = t.rows()["U1"]
    assert not own["editable"]
    other = read(t.port, t.op)["U1"]
    assert other["item"]["canClaim"] != old
    change = command(other, "CLAIM")
    demo.request(t.port, t.op, t.paths["U1"], change, 409 if old else 200)
    if not old:
        demo.request(t.port, t.op, t.paths["U1"], change)
        acquired = read(t.port, t.op)["U1"]
        assert acquired["item"]["mine"] and acquired["assignment"] == row["assignment"] + 1
        assert acquired["history"] == row["history"]
        permission(project, t.tenant, CS, "CASE", obj, "ORIGINAL", "EDIT", True)
        assert not t.rows()["U1"]["item"]["mine"] and not t.rows()["U1"]["item"]["canClaim"]
    assert t.rows()["U2"] == t.shipment
    print("仅失去原文编辑权，同事认领", 409 if old else 200, flush=True)


def revise(t, first):
    goal = TARGET | dict(revision="B3", operation="next", changedAt="2026-12-24T09:30:00-08:00")
    counter = evidence("counter", 15, "35 mm") | dict(receivedAt="2026-12-24T09:35:00-08:00")
    if first:
        t.write(t.product("CREATE", target=goal))
        t.check(0)
    body = t.record(counter)
    t.write(body)
    if not first:
        t.write(t.product("CREATE", target=goal))
    assert t.ledger["items"][0]["finding"]["current"] == "CONFLICT"
    return body


def tie(t, reverse, old):
    for k in ("U1", "U2"):
        t.act(k, "LINK")
        t.act(k, "END")
    for action in ("SPLIT", "VERIFY", "CLOSE"):
        t.act("U2", action)
    t.shipment = t.rows()["U2"]
    t.write(t.product("CREATE", target=TARGET))
    events = ("A", "B") if not reverse else ("B", "A")
    for source in events:
        t.write(t.record(evidence("photo", 15, "32 mm") | dict(source=source)))
    assert t.act("U1", "CLOSE")["pageVersion"] == 3
    t.check(0)
    # A distinct, earlier observation cannot disprove either member of the accepted group.
    t.write(t.record(evidence("photo", 10, "35 mm") | dict(source="C")))
    t.check(0)
    # A corrects its own original, including the observation time, after the decision.
    body = t.record(evidence("photo", 10, "35 mm") | dict(source="A", receivedAt="2026-12-24T09:35:00-08:00"))
    t.write(body)
    assert t.ledger["items"][0]["finding"]["current"] == "CONFLICT"
    count = 0 if old and not reverse else 1
    print("同刻同值", "".join(events), "结案 v3，A 更正，甲重开", t.rows()["U1"]["reopened"], flush=True)
    replay(t, body, count)
    if not old:
        t.write(t.record(evidence("clear", 40, "32 mm")))
        t.act("U1", "CLOSE")
        t.write(t.record(evidence("photo", 15, "35 mm") | dict(source="B")))
        t.check(1, True)
        t.write(t.record(evidence("later", 43, "35 mm")))
        t.check(2)
        print("二次结案后，旧同刻来源更正不波及新轮，较新回退只重开新轮。", flush=True)


def replay(t, body, expected):
    t.check(expected)
    t.write(body)
    assert t.ledger["duplicate"]
    t.check(expected)


def exercise(jar, legacy, old, name, env):
    settings = demo.settings()
    with services.local_project(env, temporary=True) as (project, db):
        assert project.temporary
        runtime = env | db | settings
        historical = name in ("revision", "counter")
        if historical:
            with smoke.running(legacy, toolchain.java(env), runtime) as port:
                t = Trial(port, settings)
                t.initial()
                before = t.rows()
                print("原库实办两单，甲依赖图二 v3、乙独立错发，两单已结案。", flush=True)
            if old:
                # V1026 already ran. Reproduce V24's data gap even when V24 is explicitly applied.
                runtime["SPRING_FLYWAY_OUT_OF_ORDER"] = "true"
        with smoke.running(jar, toolchain.java(env), runtime) as port:
            if historical:
                t.port = port
                rows = t.rows()
                for k in before:
                    assert before[k]["history"] == rows[k]["history"] and before[k]["result"] == rows[k]["result"]
                t.shipment = rows["U2"]
                t.check(0)
                check = provision(project, t.tenant, CS, """
                    SELECT 'pin=' || coalesce(max(display_version)::text, '-') ||
                        '/edit=' || (SELECT count(*) FROM assignment WHERE workspace='CASE' AND requires_original_edit) ||
                        '/claims=' || count(display_version) FROM case_closure_basis;
                """)
                expected = "pin=-/edit=0/claims=0" if old else "pin=3/edit=2/claims=1"
                assert expected in check.stdout
                if not old:
                    audit = provision(project, t.tenant, CS, """
                        SELECT 'migrations=' || count(*) || '/remaining=' ||
                            (SELECT count(*) FROM pg_policies WHERE policyname LIKE 'upgrade_%')
                        FROM flyway_schema_history WHERE success AND version IN ('24', '25');
                    """)
                    assert "migrations=2/remaining=0" in audit.stdout
                    assert rows["U1"]["version"] > before["U1"]["version"]
                    assert rows["U2"]["version"] > before["U2"]["version"] and rows["U2"]["verification"]
                    assert rows["U1"]["assignment"] == before["U1"]["assignment"]
                print(name, expected, flush=True)
                body = revise(t, name == "revision")
                print("升级后商品冲突，甲重开", t.rows()["U1"]["reopened"], flush=True)
                replay(t, body, 0 if old else 1)
                handoff(t, project, old)
            else:
                t = Trial(port, settings)
                tie(t, name == "BA", old)
            saved = t.rows()
        with smoke.running(jar, toolchain.java(env), runtime) as port:
            assert read(port, t.cs) == saved
            assert saved["U2"]["closed"] and saved["U2"]["reopened"] == 0
            assert all(r["item"]["ended"] for r in saved.values())
            print(name, "重启一致。乙单独立结案，两单沟通仍结束。", flush=True)


def pending_window(legacy, middle, jar, env):
    """Hold an unsent decision and a committed request across two migrations."""
    dev.check_jar(middle)
    settings = demo.settings()
    java = toolchain.java(env)
    with services.local_project(env, temporary=True) as (project, db):
        assert project.temporary
        runtime = env | db | settings
        with smoke.running(legacy, java, runtime) as port:
            t = Trial(port, settings)
            t.act("U1", "LINK")
            t.act("U1", "END")
            t.write(t.product("CREATE", target=TARGET))
            t.write(t.record(evidence("receipt", 1)))
            t.write(t.record(evidence("proof", 15, "32 mm")))
            assert t.act("U1", "CLOSE")["pageVersion"] == 3
            original = t.rows()["U1"]["history"]
            assert not t.rows()["U2"]["picture"]
            print("V23 甲单以 v3 结案，乙单未关联。", flush=True)
        with smoke.running(middle, java, runtime | {"SPRING_FLYWAY_OUT_OF_ORDER": "true"}) as t.port:
            path = t.paths["U2"]
            stale = command(t.rows()["U2"], "SPLIT")
            link = t.act("U2", "LINK")
            u2 = t.rows()["U2"]
            assert u2["version"] == stale["version"] and u2["picture"]
            t.write(t.product("CREATE", target=TARGET | dict(revision="B3", operation="next",
                                                            changedAt="2026-12-24T09:30:00-08:00")))
            assert t.rows()["U1"]["history"] == original
            print("V24 乙单提交关联，旧转查请求保持未送。甲单实见所属修订已归档。", flush=True)
        with smoke.running(jar, java, runtime) as t.port:
            initial = t.rows()
            assert initial["U1"]["history"] == original
            assert initial["U2"]["version"] > stale["version"]
            for _ in range(2):
                demo.request(t.port, t.cs, path, stale, 409)
                demo.request(t.port, t.cs, path, link)
                assert t.rows() == initial
            print("V25 跨版旧窗口两次 409，前版 LINK 原键两次 200，关联仍在。", flush=True)
            for step in ("SPLIT", "VERIFY", "END", "CLOSE"):
                t.act("U2", step)
            t.shipment = t.rows()["U2"]
            t.check(0)
            correction = t.record(evidence("changed", 15, "35 mm") | dict(receivedAt="2026-12-24T09:35:00-08:00"))
            for _ in range(2):
                t.write(correction)
                t.check(1)
            saved = t.rows()
        with smoke.running(jar, java, runtime) as port:
            assert read(port, t.cs) == saved
            print("V25 确认新版本后拆分结案。旧修订迟到反证仅甲重开一次，乙已结案，两单沟通结束，重启一致。")


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--legacy", type=Path, required=True, help="实际办结两单的 V23 合包，或保留已有实见版本的 V24 对照合包")
    cli.add_argument("--old", type=Path, help="用 V24 断言旧缺陷")
    cli.add_argument("--via", type=Path, help="仅做 V23 → V24 → 当前版的跨版旧窗口与同键对照，传入中间 V24 合包")
    cli.add_argument("--only", choices=("revision", "counter", "AB", "BA"))
    args = cli.parse_args()
    if not __debug__:
        cli.error("请勿禁用断言")
    if args.via and (args.old or args.only):
        cli.error("--via 单独与 --legacy 使用")
    jar = args.old or ROOT / dev.JAR
    for package in (args.legacy, jar):
        dev.check_jar(package)
    env = toolchain.environment()
    toolchain.check(env, docker=True, runtime_only=True)
    if args.via:
        return pending_window(args.legacy, args.via, jar, env)
    for name in [args.only] if args.only else ("revision", "counter", "AB", "BA"):
        exercise(jar, args.legacy, bool(args.old), name, env)


if __name__ == "__main__":
    main()
