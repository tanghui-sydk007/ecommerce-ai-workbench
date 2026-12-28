"""选店中断与撤权的先后顺序。只延迟本机合成服务返回的真实响应。"""
from contextlib import nullcontext
from pathlib import Path
import sys
from time import monotonic

sys.path.insert(0, str(Path(__file__).resolve().parent))
from product_session import (COPIES, DRAFTS, button, demo, expect, inspect, main, prepare, select,
                             shop, switch_away, title, ui, without_shop)


def hold(page, suffix, expected=200):
    """Hold one real response. Later reads, including the grant check, go through."""
    pending = []
    path = "**/api/demo/" + suffix

    page.route(path, lambda route: pending.append(route), times=1)

    def capture(inspect_response=None):
        deadline = monotonic() + 5
        while not pending and monotonic() < deadline:
            page.wait_for_timeout(10)  # The request event can precede the interception callback.
        (route,) = pending
        response = route.fetch()
        assert response.status == expected
        if inspect_response:
            inspect_response(response.json())
        return lambda: route.fulfill(response=response)

    return path, capture


def edits(page, label, expected, lost=None):
    expect(shop(page).locator("option")).to_have_count(2)
    ui.ready(page)
    selected = shop(page).input_value()
    seen = {}
    for mapping in DRAFTS:
        select(page, mapping)
        seen[mapping] = title(page).input_value()
        ui.capture(page, label + "-" + mapping)
    page.close()
    print(label, "返回", selected, "美日手改", [seen[m] == DRAFTS[m] for m in DRAFTS], flush=True)
    return (not expected or selected == expected) and seen == {
        key: "" if key == lost else value for key, value in DRAFTS.items()
    }


def search(browser, port, op, interrupted):
    page = prepare(browser, port, op, "L-JP")
    inspect(page, "L-JP", "list")
    selected, capture = hold(page, COPIES + "?mapping=L-JP")
    with page.expect_request(selected):
        button(page, "返回文案与交付").click()
    release = capture()
    if not interrupted:
        release()
        expect(shop(page)).to_have_value("L-JP")
        ui.ready(page)
    cancelled = []
    page.on("requestfailed", lambda r: cancelled.append(r.url.split("/")[-1]))
    with page.expect_request("**/api/demo/desk"):
        page.keyboard.press("Control+k")
    if interrupted:
        release()
    ui.ready(page)
    opened = page.locator("dialog[open]").count() == 1
    if opened:
        page.keyboard.press("Escape")
    label = "search-selected" if interrupted else "search-ready"
    print(label, "搜索打开", opened, "已中断", cancelled, flush=True)
    return edits(page, label, "L-JP") and opened


def trace(browser, port, op, project, tenant, lost, restore_first):
    page = prepare(browser, port, op, "L-US")
    page.get_by_role("link", name="审定与供货", exact=True).click()
    traces = button(page, "查看文案引用")
    expect(traces).to_have_count(2)
    traces.first.click()
    known = page.get_by_text("已核对当前保存稿与交付记录", exact=False)
    expect(known).to_have_count(1)
    label = "trace-" + (lost or "allowed") + ("-restore" if restore_first else "-back")
    with without_shop(project, tenant, lost) if lost else nullcontext():
        with page.expect_response("**/api/demo/" + COPIES + "?mapping=L-US") as reply:
            traces.last.click()
        ui.ready(page)
        assert reply.value.status == (403 if lost == "L-US" else 200)
        if reply.value.ok:
            assert {l["mapping"] for l in reply.value.json()["listings"]} == set(DRAFTS) - {lost}
        old = page.locator(".records").filter(has_text="决定记录 · L-US").count()
        visible = known.count()
        allowed = page.locator('[aria-label="店铺映射"] option[value="L-JP"]').count()
        print(label, "读取", reply.value.status, "美店审定", old, "引用数", visible, "日店可选", allowed, flush=True)
        ui.capture(page, label)
        ok = (not old and not visible) if lost == "L-US" else visible == 2 and allowed == int(not lost)
        if not restore_first:
            page.go_back()
            expect(shop(page).locator("option")).to_have_count(1)
            ui.ready(page)
    if restore_first:
        page.go_back()
    else:
        button(page, "刷新").click()
    return edits(page, label, None, lost) and ok


def refocus(browser, port, op, project, tenant, panel, revoke):
    page = prepare(browser, port, op, "L-JP")
    other = switch_away(page)
    page.bring_to_front()
    page.wait_for_function("document.hasFocus()")
    expect(shop(page)).to_have_value("L-JP")
    ui.ready(page)
    if panel == "copies":
        inspect(page, "L-JP", "list")
    path, capture = hold(page, demo.PRODUCT + panel + ("" if panel == "cutover" else "?mapping=L-JP"))
    with page.expect_request(path):
        if panel == "review":
            page.get_by_role("link", name="审定与供货", exact=True).click()
        else:
            button(page, {"cutover": "换批清单", "copies": "返回文案与交付", "display": "页面与素材核验"}[panel]).click()
    deliver = capture()
    other.bring_to_front()
    page.wait_for_function("!document.hasFocus()")
    label = "focus-" + panel + ("-denied" if revoke else "-allowed")
    reads = []
    page.on("request", lambda r: reads.append(r.url.split("/")[-1]) if "/api/demo/" in r.url else None)
    with without_shop(project, tenant, "L-JP") if revoke else nullcontext():
        page.bring_to_front()
        page.wait_for_function("document.hasFocus()")
        deliver()
        ui.ready(page)
        other.close()
        old = page.locator('[data-shop="L-JP"], .shops button[aria-pressed=true], [aria-label="店铺映射"], '
                           '[aria-label="文案店铺"]').evaluate_all(
            "nodes => nodes.some(n => (n.dataset.shop || n.value || n.innerText).includes('L-JP'))")
        print(label, "日店可见", old, "回焦后请求", reads, flush=True)
        ui.capture(page, label)
    if panel == "review":
        page.go_back()
    else:
        button(page, "刷新").click()
    return edits(page, label, "L-US" if revoke else "L-JP", "L-JP" if revoke else None) and old != revoke


def exercise(browser, port, settings, project):
    op, cs, west = (settings["WORKBENCH_DEMO_" + user] for user in ("EASTOP", "EASTCS", "WESTOP"))
    tenant = settings["SPRING_FLYWAY_PLACEHOLDERS_EAST"]
    demo.verify_imports(port, op, cs, west)
    demo.verify_reviews(port, op, cs, west)
    original = {m: demo.request(port, op, COPIES + "?mapping=" + m) for m in DRAFTS}
    results = [search(browser, port, op, mode) for mode in (True, False)]
    for lost, restore in (("L-JP", True), ("L-JP", False), ("L-US", True), (None, True)):
        results.append(trace(browser, port, op, project, tenant, lost, restore))
    for panel in ("cutover", "copies", "review", "display"):
        for revoke in (True, False):
            results.append(refocus(browser, port, op, project, tenant, panel, revoke))
    for mapping, state in original.items():
        assert demo.request(port, op, COPIES + "?mapping=" + mapping) == state
    print("服务端两店稿件及版本未变。通过", sum(results), "/", len(results), flush=True)
    assert all(results)


if __name__ == "__main__":
    main(exercise)
