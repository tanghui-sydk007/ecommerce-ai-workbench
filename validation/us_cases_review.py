"""美店售后复核。仅在一次性合成协作演示中变更测试授权和证明项。"""

import argparse
from concurrent.futures import ThreadPoolExecutor
import json
from pathlib import Path
import sys
import tempfile
from uuid import UUID, uuid4

sys.path.insert(0, str(Path(__file__).resolve().parent))
from us_cases import (CASES, supply_fixture, CS, ROOT, TARGET, button, click, command, demo, dev, display, evidence,
                      expect, login, provision, read, select, services, smoke, sync_playwright, toolchain, ui)

STORE, TASK, MATERIAL = (UUID(int=n) for n in (3, 4, 5))
OP = UUID(int=1)
CLAIM = "认领本单"
END = "核对本单沟通结束凭据"
CLOSE = "确认本单已解决并结案"


def permission(project, tenant, actor, area, obj, field, op, grant):
    if grant:
        sql = f"""
            INSERT INTO object_access (merchant_id,subject_id,store_id,workspace,object_id,field_name,operation)
            VALUES ('{UUID(tenant)}','{actor}','{STORE}','{area}','{obj}','{field}','{op}');
        """
    else:
        sql = f"""
            DELETE FROM object_access WHERE subject_id='{actor}' AND store_id='{STORE}' AND workspace='{area}'
                AND object_id='{obj}' AND field_name='{field}' AND operation='{op}';
        """
    result = provision(project, tenant, actor, sql)
    assert ("INSERT 0 1" if grant else "DELETE 1") in result.stdout


def refresh(page, order, shot):
    page.reload()
    expect(page.locator(".case-detail h2")).to_contain_text(order + "-1")
    ui.ready(page)
    ui.capture(page, shot)


def exercise(browser, project, tenant, port, cs, op, west, old):
    def compare(label, actual, previous, fixed):
        print(label, actual, flush=True)
        assert actual == (previous if old else fixed), label

    def row(order="U1"):
        return read(port, cs)[order]

    def post(order, action, expected=200):
        return demo.request(port, cs, paths[order], command(row(order), action), expected)

    page = login(browser, port, cs, "cases/us?panel=contacts&from=inbox")
    click(page, "同步美店来信")
    rows = read(port, cs)
    ids = {k: UUID(r["item"]["id"]) for k, r in rows.items()}
    paths = {k: CASES + "/" + str(obj) for k, obj in ids.items()}
    for k in ("U1", "U2"):
        post(k, "LINK")
    select(page, "U2")
    permission(project, tenant, CS, "CASE", ids["U2"], "ORIGINAL", "EDIT", False)
    refresh(page, "U2", "edit-denied")
    compare("移除乙单原文编辑权，仍可见办理按钮", button(page, END).count(), 1, 0)
    post("U2", "END", 403)
    assert not row("U2")["item"]["ended"]
    permission(project, tenant, CS, "CASE", ids["U2"], "ORIGINAL", "EDIT", True)
    refresh(page, "U2", "edit-restored")
    click(page, END)
    post("U2", "VERIFY", 409)
    post("U2", "SPLIT")
    post("U1", "VERIFY", 409)
    # Inject a valid exclusion through the disposable fixture. The US UI only offers verification.
    def misship(status, reason):
        provision(project, tenant, CS, f"""
            UPDATE case_requirement SET status='{status}', excluded_reason={reason}
              WHERE object_id='{ids["U2"]}' AND proof_kind='MISSHIP';
        """)
    misship("EXCLUDED", "'合成排除，不能当作已核实'")
    excluded = row("U2")
    compare("乙单错发项已排除，已核实及可解决结案", (excluded["verified"], excluded["canClose"]),
            (True, True), (False, False))
    if not old:
        post("U2", "CLOSE", 409)
        post("U2", "VERIFY", 409)
    misship("OPEN", "null")
    post("U2", "VERIFY")
    wrong = command(row("U2"), "CLOSE") | dict(pageVersion=7)
    demo.request(port, cs, paths["U2"], wrong, 200 if old else 409)
    compare("已核错发，结案请求混入商品版本后是否结案", row("U2")["closed"], True, False)
    if not old:
        post("U2", "CLOSE")
    shipment = row("U2")
    assert shipment["verified"] and shipment["closed"] and not shipment["picture"]

    select(page, "U1")
    click(page, END)
    product = login(browser, port, op, "goods/US-103?panel=content")
    button(product, "页面与素材核验").click()
    display.add_goal(product, TARGET)
    display.record(product, evidence("accepted", 1))
    assert not row()["canClose"]
    first = evidence("first", 10, "32 mm")
    display.record(product, first)
    ui.capture(product, "product")
    assert row()["canClose"]
    # A communication result on the ticket must also be part of this cycle's mandatory basis.
    for required in ("false", "true"):
        provision(project, tenant, CS, f"""
            UPDATE case_requirement SET required={required}
              WHERE object_id='{ids["U1"]}' AND proof_kind='COMMUNICATION';
        """)
        if required == "false":
            compare("未列为必需项的沟通，甲单可结案", row()["canClose"], True, False)
            if not old:
                post("U1", "CLOSE", 409)
    assert row()["canClose"]
    # Same instant in another offset with a different source event.
    equal = evidence("equal", 10, "32 mm") | dict(observedAt="2026-12-24T17:10:00Z")
    display.record(product, equal)
    assert row()["canClose"]
    # Two revision claims do not establish which change was displayed. The actual value agrees.
    changed = display.record(product, evidence("other-rev", 10, "32 mm") | dict(observedRevision="B1"))
    assert changed["items"][0]["finding"]["display"] == "CONFLICT"
    compare("同刻同值不同修订，甲单现状", row()["picture"]["state"], "CONFLICT", "MATCH")
    display.record(product, evidence("confirmed", 15, "32 mm"))
    refresh(page, "U1", "ready")
    with page.expect_request(lambda r: r.method == "POST" and r.url.endswith(paths["U1"])) as sent:
        click(page, CLOSE)
    request = sent.value.post_data_json
    demo.request(port, cs, paths["U1"], request)
    first_close = row()
    assert first_close["closed"] and len(first_close["history"]) == 1
    display.record(product, evidence("new-equal", 16, "32 mm"))
    newer = row()
    assert newer["picture"]["version"] > request["pageVersion"] and newer["closed"]
    retry_status = 409 if old else 200
    demo.request(port, cs, paths["U1"], request, retry_status)
    print("补录同值实见后原结案同键重试 HTTP", retry_status, flush=True)
    if not old:
        # Each call opens its own HTTP connection, with no client-side retry.
        with ThreadPoolExecutor(max_workers=2) as pool:
            retries = [pool.submit(demo.request, port, cs, paths["U1"], request) for _ in range(2)]
            assert all(r.result()["saved"] for r in retries)
        assert newer["history"] == first_close["history"]
        for replaced in (dict(pageVersion=newer["picture"]["version"]), dict(cycle=1), dict(requestId=str(uuid4()))):
            demo.request(port, cs, paths["U1"], request | replaced, 409)
        assert row() == newer
    refresh(page, "U1", "both-closed")
    for resource in (MATERIAL, TASK):
        permission(project, tenant, CS, "PRODUCT", resource, "ORIGINAL", "READ", False)
        refresh(page, "U1", f"limited-{resource.int}")
        limited = row()
        leaked = "32 mm" in json.dumps(limited["history"], ensure_ascii=False)
        compare(f"商品对象 {resource.int} 撤权，仍返回实见及历史原值", (bool(limited["picture"]["value"]), leaked),
                (resource == TASK, True), (False, False))
        if not old:
            assert not limited["picture"]["readable"]
            assert limited["history"][0]["closureId"] == first_close["history"][0]["closureId"]
            expect(page.locator(".case-detail")).to_contain_text("当前无权查看")
            assert "32 mm" not in page.locator(".case-detail section").last.inner_text()
            assert not limited["picture"]["reference"] and not limited["picture"]["asOf"]
            assert limited["closed"] and len(limited["history"]) == 1
        assert row("U2") == shipment
        permission(project, tenant, CS, "PRODUCT", resource, "ORIGINAL", "READ", True)
        assert row() == newer

    disputed = display.record(product, evidence("disagreement", 16, "35 mm"))
    assert disputed["items"][0]["finding"]["current"] == "CONFLICT"
    assert row()["reopened"] == 1 and not row()["closed"]
    assert display.record(product, evidence("disagreement", 16, "35 mm"))["duplicate"]
    assert row()["reopened"] == 1 and row("U2") == shipment
    if not old:
        demo.request(port, cs, paths["U1"], request)
        assert not row()["closed"] and row()["reopened"] == 1
        permission(project, tenant, CS, "PRODUCT", MATERIAL, "ORIGINAL", "READ", False)
        hidden = row()["history"][0]
        assert hidden["reopenedAt"] and "image-2" not in hidden["reopenReason"]
        assert "32 mm" not in hidden["reason"]
        demo.request(port, cs, paths["U1"], request, 403)
        permission(project, tenant, CS, "PRODUCT", MATERIAL, "ORIGINAL", "READ", True)
    permission(project, tenant, CS, "CASE", ids["U1"], "ORIGINAL", "READ", False)
    assert list(read(port, cs)) == ["U2"]
    demo.request(port, cs, paths["U1"], request, 403)
    permission(project, tenant, CS, "CASE", ids["U1"], "ORIGINAL", "READ", True)
    demo.request(port, cs, CASES + "/sync", {})
    vacant = row()
    assert vacant["item"]["canClaim"] and not vacant["item"]["mine"]
    refresh(page, "U1", "restored")
    page.set_viewport_size(dict(width=860, height=930))
    ui.ready(page)
    ui.capture(page, "restored-tablet")
    page.set_viewport_size(dict(width=1360, height=1120))
    compare("恢复甲单后可认领按钮", button(page, CLAIM).count(), 0, 1)
    if not old:
        claim = command(vacant, "CLAIM")
        demo.request(port, west, paths["U1"], claim, 403)
        demo.request(port, op, paths["U1"], claim, 403)
        with page.expect_request(lambda r: r.method == "POST" and r.url.endswith(paths["U1"])) as sent:
            click(page, CLAIM)
        demo.request(port, cs, paths["U1"], sent.value.post_data_json)
        demo.request(port, cs, paths["U1"], claim, 409)
        mine = row()
        assert mine["item"]["mine"] and mine["assignment"] == vacant["assignment"] + 1
        assert mine["history"] == vacant["history"] and mine["item"]["ended"]
        display.record(product, evidence("recovered", 25, "32 mm"))
        refresh(page, "U1", "claimed")
        click(page, CLOSE)
        assert row()["closed"] and len(row()["history"]) == 2 and row()["reopened"] == 1
        assert row("U2") == shipment
        print("重新认领及同键重放只推进一次，第二轮结案成功，乙单未变。", flush=True)
    return read(port, cs)


def takeover(project, tenant, port, cs, peer, rows):
    # The second demo principal receives only the original and summary for one case in this temporary DB.
    before, unaffected = rows["U1"], rows["U2"]
    obj = UUID(before["item"]["id"])
    path = CASES + "/" + str(obj)
    page = demo.request(port, peer, display.PATH + "?mapping=L-US")
    event = display.command(page["version"], "RECORD", targetId=page["items"][0]["id"],
                            evidence=evidence("rollback", 30, "35 mm")) | dict(mapping="L-US")
    demo.request(port, peer, display.PATH, event)
    active = read(port, cs)["U1"]
    assert not active["closed"] and active["reopened"] == 2
    permission(project, tenant, CS, "CASE", obj, "ORIGINAL", "READ", False)
    assert read(port, cs) == {"U2": unaffected}
    demo.request(port, peer, CASES, expected=403)
    for field in ("SUMMARY", "ORIGINAL"):
        for action in ("READ", "EDIT"):
            permission(project, tenant, OP, "CASE", obj, field, action, True)
    visible = read(port, peer)
    assert list(visible) == ["U1"] and visible["U1"]["item"]["canClaim"]
    claim = command(visible["U1"], "CLAIM")
    with ThreadPoolExecutor(max_workers=2) as pool:
        attempts = [pool.submit(demo.request, port, peer, path, claim) for _ in range(2)]
        assert all(result.result()["saved"] for result in attempts)
    owned = read(port, peer)["U1"]
    assert owned["item"]["mine"] and owned["assignment"] == active["assignment"] + 1
    assert owned["history"] == active["history"] and not owned["canClose"]
    permission(project, tenant, CS, "CASE", obj, "ORIGINAL", "READ", True)
    restored = read(port, cs)["U1"]
    assert not restored["item"]["canClaim"] and not restored["item"]["mine"]
    demo.request(port, cs, path, command(restored, "CLAIM"), 409)
    demo.request(port, cs, path, command(restored, "CLOSE"), 403)
    assert read(port, peer) == {"U1": owned} and read(port, cs)["U2"] == unaffected
    print("换人仅获甲单，双会话同键认领只推进一版。原客服恢复后不能抢单，乙单不变。", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--old", type=Path, help="用本轮返修前的同仓成品核对原反例")
    parser.add_argument("--out", type=Path)
    parser.add_argument("--chromium")
    args = parser.parse_args()
    if not __debug__:
        parser.error("请勿禁用 Python 断言")
    jar = args.old or ROOT / dev.JAR
    dev.check_jar(jar)
    env = toolchain.environment()
    toolchain.check(env, docker=True, runtime_only=True)
    settings = demo.settings()
    cs, op, west = [settings["WORKBENCH_DEMO_" + key] for key in ("EASTCS", "EASTOP", "WESTCS")]
    tenant = settings["SPRING_FLYWAY_PLACEHOLDERS_EAST"]
    expect.set_options(timeout=16000)
    with services.local_project(env, temporary=True) as (project, db), tempfile.TemporaryDirectory() as tmp:
        assert project.temporary
        ui.OUT = args.out or Path(tmp)
        ui.OUT.mkdir(parents=True, exist_ok=True)
        runtime = env | db | settings
        with sync_playwright() as pw, pw.chromium.launch(executable_path=args.chromium, headless=True) as browser:
            with smoke.running(jar, toolchain.java(env), runtime) as port:
                if not args.old:
                    supply_fixture(port, op)
                rows = exercise(browser, project, tenant, port, cs, op, west, bool(args.old))
        with smoke.running(jar, toolchain.java(env), runtime) as port:
            assert read(port, cs) == rows
            print("重启后两单、历史、沟通与归属回读一致。", flush=True)
            if not args.old:
                takeover(project, tenant, port, cs, op, rows)


if __name__ == "__main__":
    main()
