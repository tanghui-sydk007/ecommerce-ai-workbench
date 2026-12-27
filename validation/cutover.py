"""换批与售后引用。两位同事在隔离的合成协作演示内操作，不连接渠道。"""

import argparse
from pathlib import Path
import sys
import tempfile
from uuid import uuid4

sys.path.insert(0, str(Path(__file__).resolve().parent))
import collaboration as ui
import display
import products
from collaboration import ROOT, button, demo, dev, expect, login, services, smoke, sync_playwright, toolchain

CHECK = demo.PRODUCT + "cutover"


def capture(page, name):
    panel = page.locator(".content-desk")
    panel.evaluate("node => node.scrollTop = 0")
    assert panel.evaluate("node => node.scrollWidth <= node.clientWidth + 1")
    ui.capture(page, name)


def checklist(browser, port, users, originals, rows, proof):
    page = login(browser, port, users["EASTCS"])
    ui.open_task(page, "US-103", "goods")
    page.get_by_text("多语言稿件", exact=True).click()
    expect(page.locator(".assessment [data-field=spec]")).to_have_attribute("data-status", "BLOCK")
    ui.capture(page, "copy")
    with page.expect_response("**/api/demo/" + CHECK) as reply:
        button(page, "换批清单").click()
    assert reply.value.ok
    shops = reply.value.json()["shops"]
    assert demo.request(port, users["EASTOP"], CHECK)["shops"] == shops
    demo.request(port, users["WESTOP"], CHECK, expected=403)
    actions = {(s["listing"]["mapping"], r["field"]): r["action"] for s in shops for r in s["rows"]}
    assert len(actions) == 8 and [k for k, v in actions.items() if v != "KEEP"] == [("L-US", "spec")]
    assert actions["L-US", "spec"] == "CHANGE"
    us, jp = shops
    assert us["supply"]["evidenceId"] == rows["guide2"]["id"] and us["supply"]["lots"] == ["LOT-2"]
    assert jp["supply"]["lots"] == ["LOT-1"]
    for shop, copy in zip(shops, originals[:2], strict=True):
        assert shop["draftVersion"] == copy["draftVersion"]
        assert {r["field"]: r["text"] for r in shop["rows"]} == copy["draft"]
    spec = page.locator('[data-shop="L-US"] [data-field=spec]')
    expect(spec).to_contain_text("15–35 mm")
    expect(spec.locator(".basis")).to_contain_text("15–32 mm")
    expect(page.locator('[data-action="KEEP"]')).to_have_count(7)
    expect(page.locator('[data-shop="L-US"] summary')).to_contain_text("+08:00")
    expect(page.locator('[data-shop="L-JP"] summary')).to_contain_text("+09:00")
    capture(page, "checklist")
    page.set_viewport_size({"width": 390, "height": 844})
    page.locator('[data-shop="L-US"] summary').click()
    expect(page.locator('[data-shop="L-US"] details')).to_contain_text("已核对新批开始供货时刻")
    capture(page, "checklist-small")
    page.set_viewport_size({"width": 1360, "height": 1120})
    button(page.locator('[data-shop="L-JP"]'), "核对本站稿").click()
    expect(page.get_by_label("参数", exact=True)).to_have_value(originals[1]["draft"]["spec"])
    button(page, "换批清单").click()
    page.locator('[data-shop="L-US"]').get_by_role("link", name="查旧单").click()
    expect(page.get_by_label("店铺映射")).to_have_value("L-US")
    expect(page.get_by_label("查询情形")).to_have_value("OWNED")
    expect(page.get_by_label("实物证明", exact=True)).to_have_value("")
    button(page, "09:06:00").click()
    missing = products.post(page, "查询依据", "resolve")
    assert missing["pending"] and not missing["decisions"]
    page.get_by_label("实物证明", exact=True).select_option(proof["id"])
    products.lookup(page, "09:06:00", "[15,35]")
    ui.capture(page, "owned")
    page.close()
    print("两站交接 8 处，仅美店参数要改，7 处保留，供货凭据和两份原稿回读一致。", flush=True)


def link(page):
    href = page.get_by_role("link", name="查看售后引用").get_attribute("href")
    assert href.startswith(page.url.split("?")[0] + "?demo=1#/goods/US-103?panel=observation&mapping=")
    return href


def cite(browser, port, users):
    reader = users["EASTOP"]
    page = login(browser, port, users["EASTCS"])
    ui.open_task(page, "US-103", "goods")
    page.get_by_text("多语言稿件", exact=True).click()
    expect(page.locator(".assessment [data-field=spec]")).to_have_attribute("data-status", "BLOCK")
    display.enter(page)
    goal, records = display.samples()
    display.add_goal(page, goal)
    display.record(page, records[0])
    expect(button(page, "复制售后链接")).to_have_count(0)
    saved = display.record(page, records[2])
    ui.capture(page, "observation")
    ref = saved["items"][-1]["observationRef"]
    url = link(page)
    assert url.endswith("L-JP&observation=" + ref)
    page.context.grant_permissions(["clipboard-read", "clipboard-write"])
    button(page, "复制售后链接").click()
    expect(page.get_by_role("status")).to_contain_text("已复制售后链接")
    assert page.evaluate("navigator.clipboard.readText()") == url
    replay = display.record(page, records[2])
    assert replay["duplicate"] and replay["version"] == saved["version"]
    older = display.record(page, records[1])
    assert link(page) == url
    path = display.PATH + "/observations/" + ref + "?mapping=L-JP"
    cited = demo.request(port, reader, path)
    assert cited["reference"] == ref and cited["version"] == saved["version"]
    assert cited["goal"] == goal["goal"] and cited["display"] == "MATCH"
    assert cited["method"] == "MANUAL" and cited["expected"] == goal["expected"]
    assert all(cited[k] == records[2][k] for k in ("observedAt", "receivedAt", "value", "sourceRevision"))
    assert not set(cited).intersection({"staff", "actor", "source", "event", "note", "history"})
    demo.request(port, users["WESTOP"], path, expected=403)
    demo.request(port, reader, path.replace("L-JP", "L-US"), expected=403)
    peer = login(browser, port, reader)
    with peer.expect_response("**/api/demo/" + path) as reply:
        peer.goto(url)
    assert "no-store" in reply.value.headers["cache-control"]
    expect(peer.get_by_test_id("observed-value")).to_have_text(records[2]["value"])
    expect(button(peer, "登记证据")).to_have_count(0)
    peer.reload()
    expect(peer.get_by_test_id("observed-value")).to_have_text(records[2]["value"])
    capture(peer, "citation")
    assert demo.request(port, reader, display.READ) == older
    changed = display.record(page, records[3])
    demo.request(port, reader, path, expected=403)
    button(peer, "重新核对").click()
    expect(peer.locator(".citation [role=alert]")).to_contain_text("引用不可用")
    expect(peer.get_by_test_id("observed-value")).to_have_count(0)
    assert changed["items"][-1]["observationRef"] != ref
    peer.goto(link(page))
    expect(peer.get_by_test_id("observed-value")).to_have_text(records[3]["value"])
    expect(peer.locator(".citation")).to_contain_text("现状不符")
    assert demo.request(port, reader, display.READ) == changed
    peer.close()
    page.close()
    print("日店图片回执无引用，重传、迟到、跨店与跨商家拒绝、回退后旧引用失效通过。", flush=True)


def us_field(browser, port, users, project, merchant):
    # Restore the operator as the sole product writer. The service colleague has read access.
    cs = users["EASTCS"]
    revision = next(t["revision"] for t in demo.request(port, cs)["tasks"] if t["id"] == "US-103")
    demo.request(port, cs, demo.PRODUCT + "transfer",
                 dict(requestId=str(uuid4()), revision=revision, reason="HANDOFF"))
    page = login(browser, port, users["EASTOP"], "goods/US-103?panel=content")
    peer = login(browser, port, cs)
    button(page, "页面与素材核验").click()
    expect(page.locator(".shops [aria-pressed=true]")).to_contain_text("L-US")
    goal = dict(goal="CURRENT", revision="US-v3", location=dict(kind="FIELD", slot="spec"),
                expected="15–32 mm", basis="美店 B 款 LOT-2 已生效的厚度依据")
    display.add_goal(page, goal)
    proof = dict(method="MANUAL", source="美店合成核对", event="us-spec", sourceRevision="1",
                 reference="合成归档/美店参数", observedRevision="US-v3", observedAt="2026-12-20T09:15:00+08:00",
                 receivedAt="2026-12-20T09:20:00+08:00", value=goal["expected"])
    saved = display.record(page, proof)
    ref = saved["items"][0]["observationRef"]
    path = display.PATH + "/observations/" + ref + "?mapping=L-US"
    peer.goto(link(page))
    expect(peer.get_by_test_id("observed-value")).to_have_text(proof["value"])
    expect(peer.locator(".citation")).to_contain_text("只查现状")
    peer.set_viewport_size({"width": 390, "height": 844})
    capture(peer, "us-citation-small")
    assert demo.request(port, users["EASTCS"], display.PATH + "?mapping=L-US") == saved
    assert [s["action"] for s in saved["items"][0]["history"]] == ["CREATE", "RECORD"]
    ui.revoke(project, merchant, "EASTCS", "goods", partial=True)
    button(peer, "重新核对").click()
    expect(peer.locator(".citation [role=alert]")).to_contain_text("引用不可用")
    expect(peer.get_by_test_id("observed-value")).to_have_count(0)
    demo.request(port, users["EASTCS"], path, expected=403)
    demo.request(port, users["EASTCS"], CHECK, expected=403)
    cited = demo.request(port, users["EASTOP"], path)
    assert cited["value"] == proof["value"]
    peer.close()
    page.close()
    print("美店参数登记一次，独立客服只读，无新增证据。撤权清空旧值，商品同事仍可查。", flush=True)
    return path, cited


def mixed(browser, port, users, rows):
    op = users["EASTOP"]
    before = demo.request(port, op, CHECK)
    assert all(r["action"] == "KEEP" for s in before["shops"] for r in s["rows"])
    window = demo.window(rows["guide2"], 2, "L-US", "2026-12-20T09:30:00+08:00")
    demo.request(port, op, demo.PRODUCT + "supply", window | {"lots": ["LOT-1", "LOT-2"]})
    after = demo.request(port, op, CHECK)
    assert before["shops"][1] == after["shops"][1]
    assert [r["action"] for r in after["shops"][0]["rows"]] == ["KEEP", "KEEP", "NEEDS_EVIDENCE", "KEEP"]
    page = login(browser, port, op, "goods/US-103?panel=content")
    button(page, "换批清单").click()
    expect(page.locator('[data-action="NEEDS_EVIDENCE"]')).to_contain_text("混供")
    capture(page, "mixed")
    page.close()
    print("修正后 8 处保留。美店混供只把参数列为缺证，日店不变。", flush=True)


def recheck(browser, port, op, project, tenant):
    """Collect all four outcomes on the same saved copies before comparing with the expected result."""
    page = login(browser, port, op, "goods/US-103?panel=content")
    shop = page.get_by_label("文案店铺")
    title = page.get_by_label("标题", exact=True)
    jp = page.locator('[data-shop="L-JP"]')
    params = page.get_by_label("参数", exact=True)
    condition = page.get_by_label("使用限制", exact=True)
    original = demo.request(port, op, products.COPIES + "?mapping=L-JP")
    marker = "手直し中・未保存"
    alias = "コードホルダー B型"

    def select(mapping):
        shop.select_option(mapping)
        expect(shop).to_have_value(mapping)
        ui.ready(page)

    def compare(label):
        with page.expect_response("**/api/demo/" + CHECK) as response:
            button(page, "换批清单").click()
        expect(jp).to_be_visible()
        capture(page, label)
        rows = next(s["rows"] for s in response.value.json()["shops"] if s["listing"]["mapping"] == "L-JP")
        expect(jp).not_to_contain_text(marker)
        for row in rows:
            line = jp.locator(f'[data-field="{row["field"]}"]')
            expect(line).to_have_attribute("data-action", row["action"])
            expect(line).to_contain_text(row["reason"])
        button(jp, "核对本站稿").click()
        expect(shop).to_have_value("L-JP")
        return {r["field"]: r for r in rows}

    select("L-JP")
    title.fill(marker)
    compare("unsaved")
    expect(title).to_have_value(marker)
    print("直接核稿保留手改。", flush=True)
    returns = []
    for via_task in (False, True):
        title.fill(marker)
        button(page, "换批清单").click()
        page.locator('[data-shop="L-US"]').get_by_role("link", name="查旧单").click()
        expect(page.get_by_label("查询情形")).to_have_value("OWNED")
        button(page, "09:06:00").click()
        assert products.post(page, "查询依据", "resolve")["pending"]
        if via_task:
            page.get_by_role("link", name="返回原事项").click()
            page.get_by_text("多语言稿件", exact=True).click()
        else:
            page.go_back()
        expect(shop).to_be_visible()
        returned = shop.input_value()
        capture(page, "return-via-task" if via_task else "return-from-order")
        if returned != "L-JP":
            select("L-JP")
        kept = title.input_value() == marker
        returns.append((returned, kept))
        assert demo.request(port, op, products.COPIES + "?mapping=L-JP") == original
        print("查旧单", "经原事项" if via_task else "后退", "返回", returned,
              "手改保留", kept, "服务端稿件未写入。", flush=True)

    title.fill(alias)
    assert not products.post(page, "保存并校验", "copies")["confirmed"]
    assert compare("before-confirm")["title"]["action"] == "NEEDS_EVIDENCE"
    button(page, "复核此版").click()
    approved = products.post(page, "确认此版", "copies")
    assert approved["confirmed"] and approved["exportReady"]
    checked = compare("after-confirm")["title"]
    print("别名标题，确认前缺证，确认可导出后", checked["action"], flush=True)

    condition.fill("")
    blocked = products.post(page, "保存并校验", "copies")
    assert blocked["report"]["blocked"] and not blocked["confirmed"]
    incomplete = compare("missing-installation")
    assert incomplete["spec"]["action"] == "KEEP" and incomplete["title"]["action"] == "NEEDS_EVIDENCE"
    reminder = incomplete["condition"]
    params.fill("")
    title.fill(original["draft"]["title"])
    assert not products.post(page, "保存并校验", "copies")["report"]["blocked"]
    assert all(r["action"] == "KEEP" for r in compare("color-only").values())
    print("缺安装提醒", reminder["action"], "仅写颜色 4 处保留。", flush=True)

    select("L-US")
    title.fill("US unsaved edit")
    select("L-JP")
    title.fill(marker)
    button(page, "换批清单").click()
    expect(jp).to_be_visible()
    display.revoke_japan(project, tenant)
    button(page, "重新核对").click()
    expect(jp).to_have_count(0)
    expect(page.locator('[data-shop="L-US"]')).to_be_visible()
    with page.expect_response(lambda r: ("/api/demo/" + products.COPIES) in r.url) as response:
        button(page, "返回文案与交付").click()
    result = response.value
    if result.ok:
        expect(shop).to_have_value("L-US")
        expect(title).to_have_value("US unsaved edit")
        expect(page.locator("option[value='L-JP']")).to_have_count(0)
        capture(page, "remaining-shop")
    else:
        expect(page.locator("input[type=password]")).to_be_visible()
    print("撤销日店后顶部返回", result.url.split("/copies")[-1], result.status,
          "回到登录页", bool(page.locator("input[type=password]").count()), flush=True)
    page.close()
    assert returns == [("L-JP", True)] * 2
    assert checked["action"] == "KEEP" and "已确认" in checked["reason"]
    assert reminder["action"] == "CHANGE" and all(word in reminder["reason"] for word in ("桌沿", "底部", "安装空间"))
    assert result.ok


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, default=ROOT / dev.JAR, help="需复核的本机合包")
    parser.add_argument("--chromium", help="本机 Chromium 可执行文件")
    args = parser.parse_args()
    if not __debug__:
        sys.exit("请勿禁用 Python 断言。")
    env = toolchain.environment()
    jar = args.jar.resolve()
    dev.check_jar(jar)
    expect.set_options(timeout=16000)
    toolchain.check(env, docker=True, runtime_only=True)
    settings = demo.settings()
    users = {key: settings["WORKBENCH_DEMO_" + key] for key in demo.USERS}
    target = ROOT / ".local/validation"
    target.mkdir(parents=True, exist_ok=True)
    ui.OUT = Path(tempfile.mkdtemp(prefix="cutover-", dir=target))
    with services.local_project(env, temporary=True) as (project, db), sync_playwright() as pw:
        assert project.temporary
        browser = pw.chromium.launch(executable_path=args.chromium, headless=True)
        try:
            print("Chromium", browser.version, flush=True)
            with smoke.running(jar, toolchain.java(env), env | db | settings) as port:
                products.check_imports(browser, port, users)
                _, rows, proof, originals = products.check_reviews(browser, port, users)
                checklist(browser, port, users, originals, rows, proof)
                cite(browser, port, users)
                products.check_impact(browser, port, users, originals)
                handoff = us_field(browser, port, users, project, settings["SPRING_FLYWAY_PLACEHOLDERS_EAST"])
                mixed(browser, port, users, rows)
                recheck(browser, port, users["EASTOP"], project, settings["SPRING_FLYWAY_PLACEHOLDERS_EAST"])
            with smoke.running(jar, toolchain.java(env), env | db | settings) as port:
                path, cited = handoff
                assert demo.request(port, users["EASTOP"], path) == cited
                demo.request(port, users["EASTCS"], path, expected=403)
                print("重启后实见引用与撤权结果一致。", flush=True)
        finally:
            browser.close()
    print("换批与售后引用通过，截图位于", ui.OUT.relative_to(ROOT))


if __name__ == "__main__":
    main()
