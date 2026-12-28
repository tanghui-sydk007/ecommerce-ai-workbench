"""查证的直接重查和浏览器返回。使用一次性协作库、正常页面和真实响应。"""
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parent))
from product_session import (CONTENT, COPIES, DRAFTS, button, demo, expect, inspect, login, main, prepare,
                             select, shop, switch_away, title, ui, without_grant, without_shop)

RESOLVE = "**/api/demo/" + demo.PRODUCT + "resolve"


def query(page, label):
    with page.expect_response(RESOLVE) as response:
        button(page, "查询依据").click()
    assert response.value.ok
    request = response.value.request.post_data_json
    result = response.value.json()
    assert all(result[k] == request[k] for k in ("mapping", "attribute", "purpose", "use", "proofId"))
    values = [d["value"] for d in result["decisions"]]
    panel = page.locator(".lookup-result")
    expect(panel).to_contain_text(request["mapping"])
    expect(panel).to_contain_text("待核" if result["pending"] else values[0])
    print(label, request["mapping"], request["use"], request["at"], values or "待核", flush=True)
    ui.capture(page, label)
    return request, values


def back(page):
    page.get_by_role("link", name="返回原事项", exact=True).click()
    expect(page.locator("article .breadcrumb")).to_contain_text("US-103")
    ui.ready(page)
    page.go_back()
    expect(page.get_by_label("店铺映射")).to_be_visible()
    ui.ready(page)


def current(browser, port, op, action):
    page = login(browser, port, op, "goods/US-103?panel=review&mapping=L-US")
    button(page, "依据试查").click()
    button(page, "09:06:00").click()
    if action == "offset":
        page.get_by_label("查询用途").select_option("CONTENT")
        page.get_by_label("查询时间", exact=True).fill("2026-12-20T10:06")
        page.get_by_label("查询时间偏移").fill("+09:00")
    expected = query(page, action + "-first")
    assert expected[0]["at"] == ("2026-12-20T10:06:00+09:00" if action == "offset" else demo.SWITCH)
    assert expected[1] == ["[15,32]"]
    if action == "focus":
        other = switch_away(page)
        with page.expect_response("**/api/demo/desk"):
            page.bring_to_front()
        other.close()
    elif action == "back":
        back(page)
        if not page.get_by_label("查询情形").count():
            button(page, "依据试查").click()
    elif action in ("refresh", "offset"):
        button(page, "刷新").click()
    ui.ready(page)
    # No second click on a sample clock, even if the default looks plausible.
    actual = query(page, action + "-again")
    page.close()
    return actual == expected


def old_order(browser, port, op, origin, target):
    page = prepare(browser, port, op, origin)
    inspect(page, origin, "list")
    page.locator(f'[data-shop="{origin}"]').get_by_role("link", name="查旧单").click()
    store = page.get_by_label("店铺映射")
    expect(store).to_have_value(origin)
    store.select_option(target)
    expect(store).to_have_value(target)
    proof = page.get_by_label("实物证明", exact=True)
    proof.select_option(label="实物标签 · LOT-2")
    button(page, "09:06:00").click()
    first = query(page, target + "-first")
    assert first[0]["mapping"] == target and first[0]["use"] == "OWNED" and first[0]["proofId"]
    assert first[1] == ([] if target == "L-JP" else ["[15,32]"])
    back(page)
    # On the old version, also show what reselecting the identically named label would do.
    retained = store.input_value() == target and proof.input_value() == first[0]["proofId"]
    if not retained:
        proof.select_option(label="实物标签 · LOT-2")
    if button(page, "查询依据").is_disabled():
        retained = False
        button(page, "09:06:00").click()
    second = query(page, target + "-back")
    page.go_back()
    ui.ready(page)
    expect(shop(page)).to_have_value(origin)
    for mapping, draft in DRAFTS.items():
        select(page, mapping)
        expect(title(page)).to_have_value(draft)
    select(page, origin)
    inspect(page, origin, "list")
    page.locator(f'[data-shop="{origin}"]').get_by_role("link", name="查旧单").click()
    expect(store).to_have_value(origin)
    expect(proof).to_have_value("")
    page.close()
    return retained and first == second


def revoke(browser, port, op, project, tenant):
    page = login(browser, port, op, "goods/US-103?panel=review&mapping=L-US")
    button(page, "依据试查").click()
    button(page, "09:06:00").click()
    query(page, "before-revoke")
    calls = []
    page.on("request", lambda r: calls.append(r.method) if r.url.endswith("/resolve") else None)
    with without_shop(project, tenant, "L-US"):
        button(page, "刷新").click()
        expect(page.get_by_label("店铺映射")).to_have_value("L-JP")
        ui.ready(page)
        ui.capture(page, "recheck")
        guarded = button(page, "查询依据").is_disabled() and button(page, "确认查询条件").count() == 1
        if guarded:
            button(page, "刷新").click()
            ui.ready(page)
            expect(button(page, "查询依据")).to_be_disabled()
            assert not calls
            button(page, "确认查询条件").click()
        actual = query(page, "changed-shop")
        assert calls == ["POST"] and actual[0]["mapping"] == "L-JP" and not actual[1]
        guarded = guarded and actual[0]["at"] == demo.SWITCH
        print("自动换店先确认", guarded, flush=True)
    page.close()
    return guarded


def denied(browser, port, op, project, tenant):
    page = prepare(browser, port, op, "L-JP")
    with without_shop(project, tenant, "L-US"):
        with page.expect_response("**/api/demo/" + COPIES + "?mapping=L-US") as denied_shop:
            shop(page).select_option("L-US")
        assert denied_shop.value.status == 403
        ui.ready(page)
        button(page, "刷新").click()
        expect(shop(page)).to_have_value("L-JP")
        expect(title(page)).to_have_value(DRAFTS["L-JP"])
    button(page, "刷新").click()
    expect(shop(page).locator("option")).to_have_count(2)
    select(page, "L-US")
    expect(title(page)).to_have_value("")
    select(page, "L-JP")
    expect(title(page)).to_have_value(DRAFTS["L-JP"])
    page.close()
    print("单店拒读 403，另一店保稿，恢复后旧稿未回流。", flush=True)

    return True


def reader(browser, port, cs, project, tenant, panel):
    reviewer = login(browser, port, cs, CONTENT)
    select(reviewer, "L-JP")
    with without_grant(project, tenant, 2, 3, 5, "ORIGINAL", "READ"):
        suffix = "cutover" if panel == "list" else "display?mapping=L-JP"
        with reviewer.expect_response("**/api/demo/" + demo.PRODUCT + suffix) as denied_material:
            button(reviewer, "换批清单" if panel == "list" else "页面与素材核验").click()
        assert denied_material.value.status == 403
        ui.ready(reviewer)
        button(reviewer, "返回文案与交付").click()
        expect(shop(reviewer).locator("option")).to_have_count(2)
        ui.ready(reviewer)
        chosen = shop(reviewer).input_value()
        ui.capture(reviewer, "review-only-" + panel)
        print("资料拒读 403，复核返回", panel, chosen, flush=True)
    reviewer.close()
    return chosen == "L-JP"


def exercise(browser, port, settings, project):
    op, cs, west = (settings["WORKBENCH_DEMO_" + name] for name in ("EASTOP", "EASTCS", "WESTOP"))
    tenant = settings["SPRING_FLYWAY_PLACEHOLDERS_EAST"]
    demo.verify_imports(port, op, cs, west)
    demo.verify_reviews(port, op, cs, west)
    before = [demo.request(port, op, COPIES + "?mapping=" + m) for m in DRAFTS]
    results = [current(browser, port, op, action) for action in ("steady", "refresh", "focus", "back", "offset")]
    results += [old_order(browser, port, op, a, b) for a, b in (("L-US", "L-JP"), ("L-JP", "L-US"))]
    results.append(revoke(browser, port, op, project, tenant))
    results.append(denied(browser, port, op, project, tenant))
    results += [reader(browser, port, cs, project, tenant, panel) for panel in ("list", "display")]
    assert before == [demo.request(port, op, COPIES + "?mapping=" + m) for m in DRAFTS]
    print("查询与返回", results, "两店稿件及版本不变。", flush=True)
    assert all(results)


if __name__ == "__main__":
    main(exercise)
