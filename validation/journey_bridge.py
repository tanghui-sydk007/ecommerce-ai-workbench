"""只在本地临时库联调商品和投诉。--before 实测只消解冲突的双候选组合。"""
import argparse
from contextlib import nullcontext, redirect_stdout
from io import StringIO
from pathlib import Path
import shutil
import sys
import tempfile

sys.path.insert(0, str(Path(__file__).resolve().parent))
import collaboration as ui
import display
import products
import us_cases as us
from collaboration import ROOT, button, demo, dev, expect, ready, services, smoke, sync_playwright, toolchain


def home(page, shop):
    page.locator('nav a[href="#/inbox"]').click()
    expect(page.locator(".queue h1")).to_have_text("我的待办")
    ready(page)
    choice = page.get_by_label("店铺范围")
    choice.select_option(shop)
    expect(choice).to_have_value(shop)
    ready(page)


def missing(port, cs, op, browser, before):
    page = ui.login(browser, port, cs)
    control = page.get_by_label("店铺范围")
    assert not demo.request(port, op, demo.PRODUCT + "review?mapping=L-US")["supply"]["windows"]
    ui.capture(page, "home-before" if before else "home-after")
    if before:
        expect(control).to_have_count(0)
    else:
        home(page, "us")
    page.get_by_role("link", name="美店投诉工单").click()
    us.click(page, "同步美店来信")
    us.select(page, "U1")
    ui.capture(page, "empty-before" if before else "empty-after")
    if before:
        us.click(page, "关联图二核验")
        assert us.read(port, cs)["U1"]["picture"]["expected"] == "32 mm"
        assert not demo.request(port, op, display.PATH + "?mapping=L-US")["items"]
        ui.capture(page, "empty-linked")
        print("纯组合：协作无选店，空供货仍关联固定上限，商品没有对应核验位置。")
    else:
        expect(button(page, "关联图二核验")).to_have_count(0)
        expect(page.locator(".case-detail")).to_contain_text("待核供货")
        row = us.read(port, cs)["U1"]
        demo.request(port, cs, us.CASES + "/" + row["item"]["id"], us.command(row, "LINK"), 409)
        assert not us.read(port, cs)["U1"]["picture"]
    page.close()


def link(page, name):
    return page.get_by_role("link", name=name, exact=True)


def go(page, name):
    link(page, name).click()
    ready(page)


def start_at(page, stamp):
    page.get_by_label("生效起点", exact=True).fill(stamp[:16])


def decide(page, row, when):
    page.get_by_label("候选行", exact=True).select_option(row["id"])
    start_at(page, when)
    page.get_by_label("决定理由").fill("合成演示，已核对相应批次说明书")
    result = products.post(page, "确认决定", "decisions")
    ready(page)
    assert result["reviews"]["decisions"][0]["from"] == when


def supply(page, row, when):
    button(page, "供货范围").click()
    page.get_by_role("checkbox", name=row["lot"], exact=True).check()
    page.get_by_label("供货依据", exact=True).select_option(row["id"])
    start_at(page, when)
    page.get_by_label("供货理由").fill("合成演示，核对本店供货切换时刻")
    saved = products.post(page, "确认供货", "supply")
    ready(page)
    assert saved["supply"]["windows"][-1]["lots"] == [row["lot"]]
    return saved


def content(page, store):
    go(page, "多语言稿件")
    sel = page.get_by_label("文案店铺", exact=True)
    expect(sel).to_be_enabled()
    if sel.input_value() != store:
        sel.select_option(store)
    expect(sel).to_have_value(store)
    ready(page)


def checklist(page):
    with page.expect_response("**/api/demo/tasks/US-103/cutover") as response:
        button(page, "换批清单").click()
    assert response.value.ok
    ready(page)
    return {s["listing"]["mapping"]: s for s in response.value.json()["shops"]}


def select_shop(page, shop):
    field = page.get_by_label("店铺映射", exact=True)
    expect(field).to_be_visible()
    if field.input_value() != shop:
        field.select_option(shop)
    expect(field).to_have_value(shop)
    ready(page)


def cutover(page, port, cs, before_bridge=False):
    go(page, "商品资料核对")
    button(page, '填入换批样例').click()
    ledger = products.submit(page, "确认导入")
    rows = {r["recordKey"]: r for r in ledger["candidates"]}
    assert all(not r['conflict'] for r in rows.values())
    go(page, '审定与供货')
    for shop in ('L-US', 'L-JP'):
        select_shop(page, shop)
        button(page, '逐项审定').click()
        for key in ('guide1', 'color1'):
            decide(page, rows[key], demo.BEGIN)
        if shop == 'L-US':
            for key in ('guide2', 'color2'):
                decide(page, rows[key], "2026-12-20T09:05:00+08:00")
        supply(page, rows["guide1"], demo.BEGIN)
    go(page, "返回原事项")
    content(page, "L-US")
    assert products.post(page, "生成候选", "copies")["runs"][0]["status"] == "READY"
    button(page, "采用全部候选").click()
    saved = products.post(page, "保存并校验", "copies")
    assert not saved["report"]["blocked"] and "15–35 mm" in saved["draft"]["spec"]
    sel = page.get_by_label("文案店铺")
    sel.select_option("L-JP")
    expect(sel).to_have_value("L-JP")
    button(page, "粘贴人工稿").click()
    page.get_by_label("人工稿正文").fill(products.JP_DRAFT)
    button(page, "填入编辑区").click()
    jp = products.post(page, "保存并校验", "copies")
    assert not jp["report"]["blocked"]
    before = checklist(page)
    assert all(before[m]['supply']['lots'] == ['LOT-1'] for m in ("L-US", "L-JP"))
    assert all(r['action'] == 'KEEP' for shop in before.values() for r in shop["rows"])
    row = us.read(port, cs)["U1"]
    if before_bridge:
        assert row["picture"]["expected"] == "32 mm" and "supply" not in row
        assert any(r["field"] == "spec" and "35" in str(r["current"]) for r in before["L-US"]["rows"])
        print("纯组合：美店实际仍供 LOT-1（35 mm），已关联的错图目标仍为 32 mm。")
    else:
        assert row["supply"]["lot"] == "LOT-1" and row["supply"]["expected"] == "35 mm"
        assert row["labelLot"] == "LOT-2" and not row["canLink"]
        demo.request(port, cs, us.CASES + "/" + row["item"]["id"], us.command(row, "LINK"), 409)
    ui.capture(page, "before-switch")
    link(page.locator('[data-shop="L-US"]'), '审定与供货').click()
    expect(page.get_by_label('店铺映射')).to_have_value("L-US")
    switched = supply(page, rows['guide2'], demo.SWITCH)
    windows = switched['supply']['windows']
    assert windows[0]['until'] == windows[1]['from'] == demo.SWITCH
    button(page, '依据试查').click()
    products.lookup(page, "09:05:30", "[15,35]")
    products.lookup(page, "09:06:00", "[15,32]")
    go(page, "返回原事项")
    content(page, "L-US")
    after = checklist(page)
    actions = {(m, r["field"]): r["action"] for m, s in after.items() for r in s["rows"]}
    assert len(actions) == 8 and [(k, v) for k, v in actions.items() if v != "KEEP"] == [(("L-US", "spec"), "CHANGE")]
    assert after['L-US']['supply']['lots'] == ['LOT-2'] and after['L-JP']['supply']['lots'] == ['LOT-1']
    expect(page.locator('[data-shop="L-US"] [data-field="spec"] .basis')).to_contain_text('15–32 mm')
    expect(page.locator('[data-action="KEEP"]')).to_have_count(7)
    old = next(p for p in switched["proofs"] if p["mapping"] == "L-US" and p["lot"] == "LOT-1")
    link(page.locator('[data-shop="L-US"]'), '查旧单').click()
    expect(page.get_by_label("查询情形")).to_have_value("OWNED")
    button(page, "09:06:00").click()
    assert products.post(page, "查询依据", "resolve")['pending']
    page.get_by_label("实物证明", exact=True).select_option(old["id"])
    products.lookup(page, "09:06:00", "[15,35]")
    go(page, "返回原事项")
    content(page, 'L-US')
    assert checklist(page) == after
    ui.capture(page, "after-switch")
    if before_bridge:
        expect(link(page, "核对图二")).to_have_count(0)
        button(page.locator('[data-shop="L-US"]'), "核对本站稿").click()
        expect(page.get_by_label("文案店铺")).to_have_value("L-US")
        button(page, "页面与素材核验").click()
        expect(page.locator('.shops [aria-pressed=true]')).to_contain_text("L-US")
        expect(button(page, "按供货登记图二")).to_have_count(0)
        return rows
    go(page, "核对图二")
    row = us.read(port, cs)["U1"]
    assert row["supply"]["lot"] == "LOT-2" and row["supply"]["expected"] == "32 mm"
    assert row["canLink"] and not row["picture"]
    print("判批通过。旧供货 35 与实物不一致时拦截关联。切换后美店 32，清单一改七留，日店和有证旧单仍 35，缺证待核。")
    return rows


CLOSE = "确认本单已解决并结案"


def reload_case(page, order):
    page.reload()
    expect(page.locator(".case-detail h2")).to_contain_text(order + "-1")
    ready(page)


def trace(page, row, ledger):
    picture = row["picture"]
    item = ledger["items"][0]
    assert picture["locationId"] == item["id"] and picture["observationRef"] == item["observationRef"]
    go(page, "查看图二核验位置")
    page.reload()
    expect(page.get_by_label("核验位置", exact=True)).to_have_value(item["id"])
    expect(page.locator(".reading")).to_contain_text("image-2")
    expect(page.locator(".reading")).to_contain_text("40,80,310,90")
    expect(page.get_by_test_id("current")).to_contain_text(picture["value"])
    expect(button(page, "登记证据")).to_have_count(0)
    ui.capture(page, "place-" + str(picture["version"]))
    go(page, "返回原工单")
    expect(page.locator(".case-detail h2")).to_contain_text(row["line"])
    with page.expect_response(lambda response: "/display/observations/" in response.url) as reply:
        go(page, "查看本次实见")
    assert reply.value.ok
    record = reply.value.json()
    assert record["reference"] == picture["observationRef"]
    assert record["location"] == us.POSITION and record["listing"]["mapping"] == "L-US"
    assert picture["version"] == record["version"] and picture["value"] == record["value"]
    assert picture["owner"] == ledger["staff"][item["history"][picture["version"] - 1]["actor"]]
    expect(page.get_by_test_id("observed-value")).to_have_text(picture["value"])
    expect(page.locator(".citation")).to_contain_text("记录 v" + str(picture["version"]))
    ui.capture(page, "reading-" + str(picture["version"]))
    old = page.url
    go(page, "返回原工单")
    expect(page.locator(".case-detail h2")).to_contain_text(row["line"])
    return old


def counts(project, merchant, reopens):
    with redirect_stdout(StringIO()):
        values = us.provision(project, merchant, us.CS, """
            SELECT (SELECT count(*) FROM case_correction) AS targets,
                   (SELECT count(*) FROM case_correction_evidence) AS copies,
                   (SELECT count(*) FROM case_reopening) AS reopens;
        """)
    assert "1 | 0 | " + str(reopens) in " ".join(values.stdout.split())


def exercise(browser, port, op, cs, project, merchant):
    prod = ui.login(browser, port, op)
    desk = ui.login(browser, port, cs)
    # A preview selection never grants access or replaces the collaboration session.
    desk.goto(f"http://127.0.0.1:{port}/#/inbox")
    expect(link(desk, "美店投诉工单")).to_have_count(0)
    link(desk, "进入协作演示").click()
    ready(desk)
    home(desk, "jp")
    expect(link(desk, "美店投诉工单")).to_have_count(0)
    expect(link(desk, "日店客服待办")).to_be_visible()
    expect(desk.locator(".items a.task")).to_have_count(0)
    home(desk, "us")
    expect(link(desk, "日店客服待办")).to_have_count(0)
    desk.reload()
    expect(desk.get_by_label("店铺范围")).to_have_value("us")
    ready(desk)
    ui.capture(desk, "us-selected")
    home(prod, "jp")
    go(prod, "日店商品文案")
    expect(prod.get_by_label("文案店铺")).to_have_value("L-JP")
    go(prod, "返回原事项")
    expect(prod.get_by_label("店铺范围")).to_have_value("jp")
    home(prod, "us")
    expect(link(prod, "美店投诉工单")).to_have_count(0)
    ui.open_task(prod, "US-103", "goods")
    guides = cutover(prod, port, cs)
    button(prod, "按供货登记图二").click()
    expect(prod.get_by_label("应显示的值")).to_have_value("32 mm")
    saved = display.save(prod, "保存核验位置")
    target = saved["items"][0]["target"]
    assert target["location"] == us.POSITION and target["locale"] == "en-US"
    assert target["expected"] == "32 mm" and target["goal"] == "CURRENT"
    bad = display.record(prod, us.evidence("old", 5, "35 mm"))
    assert bad["items"][0]["finding"]["current"] == "MISMATCH"

    go(desk, "美店投诉工单")
    us.click(desk, "同步美店来信")
    rows = us.read(port, cs)
    assert set(rows) == {"U1", "U2"} and all(r["item"]["messages"] == 1 for r in rows.values())
    for order in ("U1", "U2"):
        us.select(desk, order)
        us.click(desk, "关联图二核验")
        us.click(desk, "核对本单沟通结束凭据")
    shared = us.read(port, cs)
    assert all(r["item"]["ended"] and not r["canClose"] and not r["closed"] for r in shared.values())
    assert shared["U1"]["label"] and not shared["U2"]["label"]
    assert shared["U1"]["picture"]["id"] == shared["U2"]["picture"]["id"]
    assert all(r["picture"]["linked"] == 2 and r["picture"]["state"] == "MISMATCH" for r in shared.values())
    expect(desk.locator(".case-detail")).to_contain_text("关联 2 单")
    expect(button(desk, CLOSE)).to_have_count(0)
    ui.capture(desk, "shared")
    previous = trace(desk, shared["U2"], bad)
    desk.get_by_text("查看本单发货补证", exact=True).click()
    expect(desk.locator(".case-detail details")).to_contain_text("应发 B，实发 A")
    us.click(desk, "解除本单错图关联，转查错发")
    split = us.read(port, cs)
    assert split["U1"]["picture"]["linked"] == 1 and split["U2"]["picture"] is None
    assert split["U2"]["shipping"] and not split["U2"]["canClose"] and not split["U2"]["verified"]
    expect(button(desk, CLOSE)).to_have_count(0)
    us.click(desk, "核实本单错发")
    us.click(desk, CLOSE)
    reload_case(desk, "U2")
    expect(desk.locator(".case-detail")).to_contain_text("第 1 次结案")
    separated = us.read(port, cs)
    assert separated["U2"]["closed"] and separated["U2"]["verified"] and not separated["U1"]["closed"]
    assert separated["U1"]["picture"]["state"] == "MISMATCH"
    assert separated["U2"]["verification"]["by"] and separated["U2"]["verification"]["at"]
    print("分单核对通过。沟通结束未自动结案。两单共用图二，错发按订单行单独核实并结案。")

    ui.capture(desk, "split-misship")
    us.select(desk, "U1")
    expect(button(desk, CLOSE)).to_have_count(0)
    fixed = display.record(prod, us.evidence("correct", 15, "32 mm"))
    display.complete_position(prod)
    prod.reload()
    expect(prod.locator(".reading .pill:not(.pending)")).to_have_text("已完成")
    assert not demo.request(port, op, display.PATH + "?mapping=L-JP")["items"]
    reload_case(desk, "U1")
    expect(desk.locator(".case-detail")).to_contain_text("待人工结案")
    observed = us.read(port, cs)
    assert observed["U1"]["canClose"] and not observed["U1"]["closed"]
    assert observed["U2"] == separated["U2"]
    assert trace(desk, observed["U1"], fixed) != previous
    with desk.expect_response(lambda response: "/display/observations/" in response.url) as denied:
        desk.goto(previous)
    assert denied.value.status == 403
    expect(desk.locator(".citation")).to_contain_text("引用不可用")
    go(desk, "返回原工单")
    us.select(desk, "U1")
    us.click(desk, CLOSE)
    reload_case(desk, "U1")
    expect(desk.locator(".case-detail")).to_contain_text("实见 32 mm")
    expect(desk.locator(".case-counts")).to_contain_text("当前结案 2")
    ui.capture(desk, "closed")
    us.select(desk, "U2")
    reload_case(desk, "U2")
    expect(desk.locator(".case-detail")).to_contain_text("已按本订单行核实错发")
    both = us.read(port, cs)
    assert all(r["closed"] and r["item"]["ended"] and len(r["history"]) == 1 for r in both.values())
    assert "v3" in both["U1"]["history"][0]["reason"] and both["U1"]["picture"]["version"] == 3
    assert both["U2"] == separated["U2"]
    counts(project, merchant, 0)
    home(desk, "us")
    desk.reload()
    expect(desk.locator(".us-totals")).to_contain_text("沟通结束 2/2 · 已结案 2/2")
    expect(desk.locator(".items")).to_contain_text("现售 LOT-2 · 上限 32 mm")
    ui.capture(desk, "summary")
    desk.set_viewport_size({"width": 390, "height": 844})
    assert desk.evaluate("document.documentElement.scrollWidth <= innerWidth")
    ui.capture(desk, "summary-mobile")
    print("刷新回看通过。工单直达位置和实见，再返回原单。旧引用已失效。结案 2/2，纠正目标 1，客服复制证据 0。")

    rollback = us.evidence("rollback", 20, "35 mm")
    display.record(prod, rollback)
    display.record(prod, rollback)
    desk.reload()
    expect(desk.locator(".us-totals")).to_contain_text("已结案 1/2 · 重开 1")
    go(desk, "美店投诉工单")
    us.select(desk, "U1")
    expect(desk.locator(".case-detail")).to_contain_text("已重开")
    final = us.read(port, cs)
    assert final["U2"] == both["U2"] and final["U1"]["reopened"] == 1
    assert not final["U1"]["closed"] and final["U1"]["item"]["ended"]
    counts(project, merchant, 1)
    print("重开回归通过。较晚的错误实见重复登记，仅错图单重开一次，错发单和沟通记录不变。")

    # Try an old close command against a changed supply while the displayed value still matches.
    display.record(prod, us.evidence("again", 22, "32 mm"))
    pending = us.read(port, cs)["U1"]
    assert pending["canClose"]
    stale = us.command(pending, "CLOSE")
    path = us.CASES + "/" + pending["item"]["id"]
    for version, guide, lots in [(2, "guide2", ["LOT-1", "LOT-2"]), (3, "guide1", ["LOT-1"])]:
        window = demo.window(guides[guide], version, "L-US", f"2026-12-20T09:{version}0:00+08:00")
        demo.request(port, op, demo.PRODUCT + "supply", window | {"lots": lots})
        changed = us.read(port, cs)
        row = changed["U1"]
        assert row["targetChanged"] and not row["canClose"] and row["picture"]["expected"] == "32 mm"
        assert row["history"] == pending["history"] and changed["U2"] == both["U2"]
        demo.request(port, cs, path, stale, 409)
        if len(lots) > 1:
            assert "混供" in row["supply"]["gap"] and row["supply"]["expected"] is None
        else:
            assert row["supply"]["expected"] == "35 mm"
        reload_case(desk, "U1")
        expect(desk.locator(".case-detail")).to_contain_text("供货依据已变")
        expect(button(desk, CLOSE)).to_have_count(0)
    print("供货变动核对通过。混供和再切回旧批均拒绝旧页面结案，已结案历史和错发单不变。")


def exercise_pair(browser, port, op, cs, project, merchant):
    """Use the standard panel by hand when there is no link from the checklist."""
    prod = ui.login(browser, port, op)
    expect(prod.get_by_label("店铺范围")).to_have_count(0)
    desk = ui.login(browser, port, cs)
    preview = ui.login(browser, port, cs)
    preview.goto(f"http://127.0.0.1:{port}/#/inbox")
    scope = preview.get_by_label("店铺范围")
    scope.select_option("us")
    expect(scope).to_have_value("us")
    expect(link(preview, "美店投诉工单")).to_have_count(0)
    ui.capture(preview, "preview-selection")
    preview.close()
    ui.open_task(prod, "US-103", "goods")
    cutover(prod, port, cs, before_bridge=True)
    goal = {key: value for key, value in us.TARGET.items() if key not in ("operation", "changedAt")}
    display.add_goal(prod, goal | {"goal": "CURRENT"})
    bad = display.record(prod, us.evidence("old", 5, "35 mm"))
    assert bad["items"][0]["finding"]["current"] == "MISMATCH"
    go(desk, "美店投诉工单")
    us.click(desk, "同步美店来信")
    assert len(us.read(port, cs)) == 2
    for order in ("U1", "U2"):
        us.select(desk, order)
        if order == "U2":
            us.click(desk, "关联图二核验")
        us.click(desk, "核对本单沟通结束凭据")
    shared = us.read(port, cs)
    assert all(r["item"]["ended"] and not r["closed"] and not r["canClose"]
               and r["picture"]["state"] == "MISMATCH" for r in shared.values())
    assert shared["U1"]["picture"]["id"] == shared["U2"]["picture"]["id"]
    expect(link(desk, "查看图二核验位置")).to_have_count(0)
    expect(link(desk, "查看本次实见")).to_have_count(0)
    ui.capture(desk, "pair-shared")
    desk.get_by_text("查看本单发货补证", exact=True).click()
    expect(desk.locator(".case-detail details")).to_contain_text("应发 B，实发 A")
    us.click(desk, "解除本单错图关联，转查错发")
    expect(button(desk, CLOSE)).to_have_count(0)
    us.click(desk, "核实本单错发")
    us.click(desk, CLOSE)
    reload_case(desk, "U2")
    separated = us.read(port, cs)
    assert separated["U2"]["closed"] and separated["U2"]["verified"] and not separated["U1"]["closed"]
    assert not separated["U2"]["picture"] and separated["U1"]["picture"]["linked"] == 1
    ui.capture(desk, "split-misship")
    us.select(desk, "U1")
    expect(button(desk, CLOSE)).to_have_count(0)
    fixed = display.record(prod, us.evidence("correct", 15, "32 mm"))
    display.complete_position(prod)
    expect(link(prod, "查看售后引用")).to_be_visible()
    assert fixed["items"][0]["observationRef"]
    reload_case(desk, "U1")
    good = us.read(port, cs)["U1"]
    assert good["canClose"] and not good["closed"] and good["picture"]["version"] == 3
    assert good["picture"]["value"] == "32 mm" and "observationRef" not in good["picture"]
    us.click(desk, CLOSE)
    reload_case(desk, "U1")
    expect(desk.locator(".case-counts")).to_contain_text("当前结案 2")
    ui.capture(desk, "pair-closed")
    us.select(desk, "U2")
    reload_case(desk, "U2")
    expect(desk.locator(".case-detail")).to_contain_text("已按本订单行核实错发")
    both = us.read(port, cs)
    assert both["U2"] == separated["U2"] and all(r["closed"] and r["item"]["ended"] for r in both.values())
    counts(project, merchant, 0)
    go(desk, "返回待办")
    desk.reload()
    ready(desk)
    expect(desk.locator(".us-totals")).to_have_count(0)
    expect(desk.locator(".items")).not_to_contain_text("已结案 2/2")
    ui.capture(desk, "pair-back")
    go(desk, "美店投诉工单")
    expect(desk.locator(".case-counts")).to_contain_text("当前结案 2")
    print("纯组合：手动核验图二 35→32 后，两单分流结案、刷新工单回读 2/2。首页无汇总，工单无位置和实见跳转。")


def focus_roundtrip(browser, port, op, project, tenant):
    """A renewed listing grant must not restore a draft lost on the focused display page."""
    import product_session as session

    results = []
    for lost in (None, "L-JP", "L-US"):
        page = session.prepare(browser, port, op, "L-US")
        session.inspect(page, "L-US", "list")
        with page.expect_response("**/display?mapping=L-US") as loaded:
            go(page, "核对图二")
        assert loaded.value.ok
        ready(page)
        with session.without_shop(project, tenant, lost) if lost else nullcontext():
            with page.expect_response("**/api/demo/desk") as check:
                button(page, "刷新").click()
            assert check.value.ok
            expected = set(session.DRAFTS) - {lost}
            assert set(check.value.json()["productMappings"]) == expected
            if lost == "L-US":
                expect(page.locator(".content-desk")).to_contain_text("当前范围无法打开这条记录")
                expect(button(page, "登记证据")).to_have_count(0)
            else:
                expect(button(page, "重新读取")).to_be_visible()
            ready(page)
        page.go_back()
        expect(session.shop(page).locator("option")).to_have_count(2)
        ready(page)
        kept = {}
        for mapping, value in session.DRAFTS.items():
            session.select(page, mapping)
            actual = session.title(page).input_value()
            kept[mapping] = actual == value
            if mapping == lost:
                record = demo.request(port, op, session.COPIES + "?mapping=" + mapping)
                assert actual == ((record.get("draft") or {}).get("title") or "")
        print("图二核验授权对照", lost or "正常对照", "美日未保存稿保留", list(kept.values()), flush=True)
        results.append(kept == {m: m != lost for m in session.DRAFTS})
        page.close()
    assert all(results), "撤权后重新放开的店铺不应恢复旧手稿"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--before", type=Path)
    parser.add_argument("--chromium", default=shutil.which("chromium"))
    parser.add_argument("--out", type=Path)
    args = parser.parse_args()
    if not __debug__:
        parser.error("请启用断言")
    jar = args.before or ROOT / dev.JAR
    dev.check_jar(jar)
    env = toolchain.environment()
    toolchain.check(env, docker=True, runtime_only=True)
    settings = demo.settings()
    cs, op = (settings["WORKBENCH_DEMO_" + k] for k in ("EASTCS", "EASTOP"))
    with services.local_project(env, temporary=True) as (project, db), tempfile.TemporaryDirectory() as tmp:
        assert project.temporary
        ui.OUT = args.out or Path(tmp)
        ui.OUT.mkdir(exist_ok=True, parents=True)
        with smoke.running(jar, toolchain.java(env), env | db | settings) as port, sync_playwright() as pw:
            with pw.chromium.launch(executable_path=args.chromium, headless=True) as browser:
                missing(port, cs, op, browser, bool(args.before))
                scenario = exercise_pair if args.before else exercise
                tenant = settings["SPRING_FLYWAY_PLACEHOLDERS_EAST"]
                scenario(browser, port, op, cs, project, tenant)
                if not args.before:
                    focus_roundtrip(browser, port, op, project, tenant)


if __name__ == "__main__":
    main()
