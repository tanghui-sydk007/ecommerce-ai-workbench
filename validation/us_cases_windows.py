"""双窗口决定、冲突票隔离与经办历史。仅用临时合成库。"""
import argparse
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import sys
from threading import Barrier
from uuid import UUID, uuid4

sys.path.insert(0, str(Path(__file__).resolve().parent))
from us_cases import (CASES, CS, POSITION, ROOT, TARGET, button, click, command, demo, dev, display, expect,
                      login, provision, read, select, services, smoke, sync_playwright, toolchain, ui)
from us_cases_basis import Trial
from us_cases_review import OP, STORE, permission
from us_cases_routes import capture


def conflict(project, port, settings, old):
    cs = settings["WORKBENCH_DEMO_EASTCS"]
    tenant = settings["SPRING_FLYWAY_PLACEHOLDERS_EAST"]
    first = UUID(int=0x201)
    permission(project, tenant, CS, "CASE", first, "ORIGINAL", "EDIT", False)
    demo.request(port, cs, CASES + "/sync", {})
    assert list(read(port, cs)) == ["U2"]
    permission(project, tenant, CS, "CASE", first, "ORIGINAL", "EDIT", True)
    def market(value):
        result = provision(project, tenant, CS, f"""
            UPDATE case_order_ref SET market='{value}' WHERE store_id='{STORE}' AND order_ref='U2';
        """)
        assert "UPDATE 1" in result.stdout
    market("JP")
    for _ in range(2):
        demo.request(port, cs, CASES + "/sync", {}, 409)
        rows = read(port, cs)
        assert set(rows) == ({"U2"} if old else {"U1", "U2"})
        assert all(r["item"]["messages"] == 1 for r in rows.values())
    print("一单来源冲突，重复同步均 409，正常甲单入库数", int("U1" in rows), flush=True)
    market("US")


def windows(t, browser, old):
    a, b = (login(browser, t.port, t.cs, "cases/us?panel=contacts&from=inbox") for _ in range(2))
    for page in (a, b):
        select(page, "U2")
    before = t.rows()["U2"]
    a.get_by_text("查看本单发货补证", exact=True).click()
    with b.expect_request(lambda r: r.method == "POST" and r.url.endswith(t.paths["U2"])) as link:
        click(b, "关联图二核验")
    linked = t.rows()["U2"]
    assert linked["picture"] and not linked["shipping"]
    assert linked["version"] == before["version"] + (0 if old else 1)
    demo.request(t.port, t.cs, t.paths["U2"], link.value.post_data_json)
    assert t.rows()["U2"] == linked
    # A is still displaying the unlinked slip. Only B has confirmed the association.
    with a.expect_response(lambda r: r.request.method == "POST" and r.url.endswith(t.paths["U2"])) as write:
        click(a, "转查本单错发")
    assert write.value.status == (200 if old else 409)
    fresh = t.rows()["U2"]
    print("窗口乙已关联，甲旧窗口转查", write.value.status, "关联保留", bool(fresh["picture"]), flush=True)
    if old:
        assert fresh["excluded"] and not fresh["picture"]
        expect(a.locator(".case-detail")).to_contain_text("已解除本单")
    else:
        assert fresh == linked
        expect(a.locator(".case-detail")).to_contain_text("同一改图事项")
        expect(a.get_by_text("事项已变更或有调用待核实，请核对最新记录。", exact=True)).to_be_visible()
        demo.request(t.port, t.cs, t.paths["U2"], link.value.post_data_json | dict(requestId=str(uuid4())), 409)
    capture(a, "old-window")
    if not old:
        a.get_by_text("查看本单发货补证", exact=True).click()
        click(a, "解除本单错图关联，转查错发")
        assert t.rows()["U2"]["version"] == linked["version"] + 1
    # Two independent HTTP sessions race with the same confirmation.
    shipment = t.rows()["U2"]
    req = command(shipment, "VERIFY")
    with ThreadPoolExecutor(max_workers=2) as pool:
        jobs = [pool.submit(demo.request, t.port, t.cs, t.paths["U2"], req) for _ in range(2)]
        assert all(j.result()["saved"] for j in jobs)
    verified = t.rows()["U2"]
    if not old:
        assert verified["verification"]["by"] == "陈默" and verified["verification"]["at"]
    assert verified["verified"] and verified["version"] == shipment["version"] + (0 if old else 1)
    demo.request(t.port, t.cs, t.paths["U2"], command(shipment, "END"), 200 if old else 409)
    if not old:
        t.act("U2", "END")
    t.act("U2", "CLOSE")
    saved = t.rows()["U2"]
    assert saved["closed"] and len(saved["history"]) == 1
    for body in (link.value.post_data_json, req):
        demo.request(t.port, t.cs, t.paths["U2"], body)
    assert t.rows()["U2"] == saved
    b.reload()
    expect(b.locator(".case-detail")).to_contain_text("第 1 次结案")
    assert ("错发核实人" in b.locator(".case-detail").inner_text()) != old
    capture(b, "verified")
    a.close()
    b.close()
    print("错发确认双会话同键重放，乙单结案一次，甲单未变。", flush=True)


def show_hint(page, name):
    assert not page.locator("input[type=password]").count()
    original = page.viewport_size
    for suffix, size in (("", original), ("-tablet", dict(width=860, height=930))):
        page.set_viewport_size(size)
        hint = page.locator(".reading").get_by_text("重开", exact=False).last
        hint.scroll_into_view_if_needed()
        expect(hint).to_be_in_viewport()
        page.screenshot(path=ui.OUT / (name + suffix + ".png"), animations="disabled")
    page.set_viewport_size(original)


def positions(t, browser, old):
    page = login(browser, t.port, t.op, "goods/US-103?panel=content")
    expect(page.get_by_label("文案店铺")).to_have_value("L-US")
    button(page, "页面与素材核验").click()
    display.add_goal(page, TARGET)
    reading = page.locator(".reading")
    expect(reading).to_contain_text("工单")
    show_hint(page, "linked-slot")
    display.add_goal(page, TARGET | dict(location=POSITION | dict(slot="image-3"), operation="other"))
    expect(reading).to_contain_text("image-3")
    assert ("工单" in reading.inner_text()) == old
    show_hint(page, "other-slot")
    page.close()


def inherited(t, project, browser, old):
    row = t.rows()["U1"]
    obj = UUID(row["item"]["id"])
    assert not row["picture"] and not row["item"]["ended"]
    for field in ("SUMMARY", "ORIGINAL"):
        for op in ("READ", "EDIT"):
            permission(project, t.tenant, OP, "CASE", obj, field, op, True)
    permission(project, t.tenant, CS, "CASE", obj, "ORIGINAL", "EDIT", False)
    mine = read(t.port, t.op)["U1"]
    demo.request(t.port, t.op, t.paths["U1"], command(mine, "CLAIM"))
    page = login(browser, t.port, t.op, "cases/us?panel=contacts&from=inbox")
    select(page, "U1")
    assert ("接手记录" in page.locator(".case-detail").inner_text()) != old
    capture(page, "takeover")
    page.close()
    if not old:
        claimed = read(t.port, t.op)["U1"]
        assert len(claimed["claims"]) == 1 and claimed["claims"][0]["by"] == "林夏"
        compete(t, claimed)


def compete(t, row):
    # Both sessions start from the very same version. The winner is deliberately unspecified.
    gate = Barrier(2)
    path = t.paths["U1"]
    before = t.rows()["U2"]

    def submit(body):
        gate.wait(timeout=5)
        try:
            demo.request(t.port, t.op, path, body)
            return 200
        except RuntimeError as error:
            if "实际 HTTP 409" not in str(error):
                raise
            return 409

    writes = [command(row, action) for action in ("LINK", "END")]
    with ThreadPoolExecutor(max_workers=2) as pool:
        codes = list(pool.map(submit, writes))
    assert sorted(codes) == [200, 409]
    after = read(t.port, t.op)["U1"]
    assert after["version"] == row["version"] + 1
    assert bool(after["picture"]) == (codes[0] == 200) and after["item"]["ended"] == (codes[1] == 200)
    for body, code in zip(writes, codes):
        demo.request(t.port, t.op, path, body, code)
    assert read(t.port, t.op)["U1"] == after and t.rows()["U2"] == before
    print("竞写 LINK 和 END，一笔 200、一笔 409。重放版本只推进一次，另一单不变。", flush=True)


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--old", type=Path)
    cli.add_argument("--out", type=Path, required=True)
    cli.add_argument("--chromium")
    args = cli.parse_args()
    if not __debug__:
        cli.error("请勿禁用断言")
    jar = args.old or ROOT / dev.JAR
    dev.check_jar(jar)
    ui.OUT = args.out
    ui.OUT.mkdir(parents=True, exist_ok=True)
    env = toolchain.environment()
    toolchain.check(env, docker=True, runtime_only=True)
    settings = demo.settings()
    expect.set_options(timeout=18000)
    with services.local_project(env, temporary=True) as (project, db):
        assert project.temporary
        runtime = env | db | settings
        with smoke.running(jar, toolchain.java(env), runtime) as port:
            conflict(project, port, settings, bool(args.old))
            t = Trial(port, settings)
            with sync_playwright() as pw, pw.chromium.launch(executable_path=args.chromium, headless=True) as browser:
                windows(t, browser, bool(args.old))
                positions(t, browser, bool(args.old))
                inherited(t, project, browser, bool(args.old))
            saved = t.rows()
        with smoke.running(jar, toolchain.java(env), runtime) as port:
            assert read(port, t.cs) == saved
            print("重启后两单关联、结案与接手历史一致。", flush=True)


if __name__ == "__main__":
    main()
