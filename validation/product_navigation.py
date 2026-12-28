"""售后引用返回与跨历史同网址试查。使用一次性合成库和真实 Chromium 历史条目。"""
from contextlib import nullcontext
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parent))
from product_assignment import provision, read, save_pair
from product_permissions import saves
from product_requery import query
from product_session import (DRAFTS, button, demo, display, expect, inspect, login, main, prepare,
                             select, shop, title, ui, without_grant, without_shop)
from products import post


def visit(page, earlier, mode):
    page.get_by_role("link", name="审定与供货").click()
    button(page, "依据试查").click()
    if mode == "owned":
        if earlier:
            page.get_by_label("店铺映射").select_option("L-JP")
            expect(page.get_by_label("店铺映射")).to_have_value("L-JP")
        page.get_by_label("查询情形").select_option("OWNED")
        page.get_by_label("实物证明", exact=True).select_option(label="实物标签 · " + ("LOT-2" if earlier else "LOT-1"))
    button(page, "09:06:00" if earlier else "09:05:30").click()
    return query(page, mode + ("-first" if earlier else "-second"))


def jump(page, delta):
    # Only traverse the entries created by real clicks. The URL does not change.
    page.evaluate("""delta => new Promise((done, fail) => {
        const timer = setTimeout(() => fail(new Error('Missing popstate')), 5000)
        window.addEventListener('popstate', () => { clearTimeout(timer); done(true) }, {once: true})
        history.go(delta)
    })""", delta)
    ui.ready(page)


def same_url(browser, port, op, project, tenant, mode):
    page = login(browser, port, op, "goods/US-103")
    first = visit(page, True, mode)
    url = page.url
    page.get_by_role("link", name="返回原事项", exact=True).click()
    second = visit(page, False, mode)
    assert page.url == url and first != second
    assert first[1] == ([] if mode == "owned" else ["[15,32]"]) and second[1] == ["[15,35]"]
    requests = []
    page.on("request", lambda req: requests.append(req.method) if req.url.endswith("/resolve") else None)
    with without_shop(project, tenant, "L-US") if mode == "revoked" else nullcontext():
        jump(page, -2)
        assert page.url == url and not requests
        clear = not page.locator(".lookup-result").count()
        if mode == "revoked":
            guarded = button(page, "查询依据").is_disabled() and button(page, "确认查询条件").count() == 1
            ui.capture(page, "revoked-back")
            if guarded:
                expect(page.get_by_label("店铺映射")).to_have_value("L-JP")
                page.get_by_label("查询属性").select_option("quantity")
                page.get_by_label("查询属性").select_option("thickness")
                expect(button(page, "查询依据")).to_be_disabled()
                button(page, "确认查询条件").click()
                assert not requests
                actual, _ = query(page, "revoked-confirmed")
                assert actual["mapping"] == "L-JP" and actual["at"] == first[0]["at"] and requests == ["POST"]
            print("同网址撤店", "先确认", guarded, "旧结果已清", clear, flush=True)
            page.close()
            return guarded and clear
        back = query(page, mode + "-back")
        jump(page, 2)
        assert page.url == url and requests == ["POST"]
        fresh = not page.locator(".lookup-result").count()
        forward = query(page, mode + "-forward")
        assert requests == ["POST", "POST"]
    print("同网址", mode, "后退", first == back, "前进", second == forward, "旧结果已清", clear and fresh, flush=True)
    page.close()
    return first == back and second == forward and clear and fresh


def citation(browser, port, op, cs, project, tenant, drafts, path):
    before = save_pair(port, op, drafts)
    page = prepare(browser, port, op, "L-JP")
    writes = saves(page)
    inspect(page, "L-JP", "display")
    page.get_by_role("link", name="查看售后引用").click()
    expect(page.get_by_test_id("observed-value")).to_have_text("35 mm")
    ui.ready(page)
    with without_grant(project, tenant, 1, 3, 5, "ORIGINAL", "READ"):
        with page.expect_response("**/api/demo/" + demo.PRODUCT + "questions") as denied:
            button(page, "重新核对").click()
        assert denied.value.status == 403
        expect(page.locator(".citation [role=alert]")).to_contain_text("引用不可用")
        expect(page.get_by_test_id("observed-value")).to_have_count(0)
        ui.ready(page)
        if path == "back":
            page.go_back()
        else:
            page.get_by_role("link", name="返回商品事项").click()
            page.get_by_text("多语言稿件", exact=True).click()
        expect(shop(page)).to_be_enabled()
        ui.ready(page)
        expect(shop(page).locator("option")).to_have_count(2)
        assert all(read(port, op, m)["canConfirm"] for m in DRAFTS) and not title(page).is_editable()
        selected = shop(page).input_value()
        button(page, "复核此版").click()
        dialog = page.get_by_role("dialog", name="复核稿件版本")
        expect(dialog).to_contain_text(before[selected]["draft"]["title"])
        expect(dialog).to_contain_text("v" + str(before[selected]["draftVersion"]))
        ui.capture(page, "citation-" + path)
        assert not writes
        if selected == "L-JP":
            confirmed = post(page, "确认此版", "copies")
            assert confirmed["mapping"] == "L-JP" and confirmed["confirmed"] and writes == ["L-JP"]
        else:
            page.keyboard.press("Escape")
        after = {m: read(port, cs, m) for m in DRAFTS}
        assert [m for m, state in after.items() if state["confirmed"]] == writes
        for mapping, state in after.items():
            assert state["draft"] == drafts[mapping] and state["draftVersion"] == before[mapping]["draftVersion"]
            assert state["version"] == before[mapping]["version"] + int(mapping in writes)
    button(page, "刷新").click()
    ui.ready(page)
    for mapping in DRAFTS:
        select(page, mapping)
        expect(title(page)).to_have_value(drafts[mapping]["title"])
    print("售后引用", path, "资料 403，返回及弹窗", selected, "提交与同事回读", writes, "旧稿未回流", flush=True)
    page.close()
    return selected == "L-JP"


def exercise(browser, port, settings, project):
    op, cs, west = (settings["WORKBENCH_DEMO_" + name] for name in ("EASTOP", "EASTCS", "WESTOP"))
    tenant = settings["SPRING_FLYWAY_PLACEHOLDERS_EAST"]
    drafts = provision(port, op, cs, west)
    target, records = display.samples()
    create = display.command(0, "CREATE", target=target)
    demo.request(port, op, display.PATH, create)
    saved = demo.request(port, op, display.PATH,
                         display.command(1, "RECORD", targetId=create["requestId"], evidence=records[2]))
    results = [citation(browser, port, op, cs, project, tenant, drafts, path) for path in ("back", "task")]
    results += [same_url(browser, port, op, project, tenant, mode) for mode in ("current", "owned", "revoked")]
    assert demo.request(port, op, display.READ) == saved
    print("返回与试查", results, "实见未变", flush=True)
    assert all(results)


if __name__ == "__main__":
    main(exercise)
