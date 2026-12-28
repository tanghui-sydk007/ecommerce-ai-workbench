"""真实合包与一次性协作库。只在库中变更一项授权或延迟原响应，不替换接口数据。"""
from contextlib import ExitStack
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parent))
from product_assignment import confirm, provision, read, save_pair
from product_scope import hold
from product_session import (CONTENT, COPIES, DRAFTS, button, demo, display, expect, login, main, prepare,
                             select, shop, switch_away, title, ui, without_grant, without_shop)
from cutover import link
from products import post


def review(browser, port, op, cs, drafts, project, tenant, gain, action):
    with ExitStack() as stack:
        def drop():
            stack.enter_context(without_grant(project, tenant, 2, 3, 5, "ORIGINAL", "READ"))
        if gain:
            drop()
        return confirm(browser, port, op, cs, drafts, action, False, stack.close if gain else drop)


def leave(page):
    page.get_by_role("link", name="返回原事项", exact=True).click()
    expect(page.get_by_text("多语言稿件", exact=True)).to_be_visible()


def reopen(page):
    page.get_by_text("多语言稿件", exact=True).click()
    expect(shop(page)).to_be_enabled()
    ui.ready(page)


def saves(page):
    writes = []
    page.on("request", lambda r: writes.append(r.post_data_json["mapping"]) if
            r.method == "POST" and r.url.endswith(COPIES) else None)
    return writes


def denied(browser, port, op, project, tenant, lost, operation, early=False):
    other = next(m for m in DRAFTS if m != lost)
    page = prepare(browser, port, op, lost)
    before = {m: read(port, op, m) for m in DRAFTS}
    writes = saves(page)
    path, capture = hold(page, COPIES, 403)
    with without_shop(project, tenant, lost, operation):
        with page.expect_request(path):
            button(page, "保存并校验").click()
        release = capture()
        leave(page)
        if not early:
            release()
            ui.ready(page)
    if early:
        release()
        ui.ready(page)
    reopen(page)
    select(page, other)
    expect(title(page)).to_have_value(DRAFTS[other])
    select(page, lost)
    label = "denied-" + operation + "-" + lost + ("-early" if early else "")
    ui.capture(page, label)
    assert writes == [lost] and all(read(port, op, m) == before[m] for m in DRAFTS)
    clean = title(page).input_value() == before[lost]["draft"]["title"]
    print(label, "保存 403，已存版本不变，另一店保稿，原店仅见已存稿", clean, flush=True)
    page.context.close()
    return clean


def readonly(browser, port, op, project, tenant):
    page = prepare(browser, port, op, "L-JP")
    with without_shop(project, tenant, "L-JP", "EDIT"):
        button(page, "刷新").click()
        expect(shop(page)).to_have_value("L-JP")
        ui.ready(page)
        saved = read(port, op, "L-JP")
        ok = (not title(page).is_editable() and not button(page, "保存并校验").count()
              and title(page).input_value() == saved["draft"]["title"])
        ui.capture(page, "readonly")
        select(page, "L-US")
        expect(title(page)).to_have_value(DRAFTS["L-US"])
    button(page, "刷新").click()
    ui.ready(page)
    select(page, "L-JP")
    assert title(page).is_editable()
    clean = title(page).input_value() == saved["draft"]["title"]
    print("readonly 只撤编辑，另一店保稿，只读入口正确", ok, "恢复后仅见已存稿", clean, flush=True)
    page.context.close()
    return ok and clean


def normalized(browser, port, op, drafts, order):
    page = prepare(browser, port, op, "L-JP")
    if order == "focus":
        other = switch_away(page)
        page.bring_to_front()
        page.wait_for_function("document.hasFocus()")
        ui.ready(page)
    before = read(port, op, "L-JP")
    original = drafts["L-JP"]["title"]
    expected = "コードホルダー B型" if before["draft"]["title"] == original else original
    title(page).fill(expected + ("" if order == "plain" else "  "))
    writes = saves(page)
    path, capture = hold(page, COPIES)
    with page.expect_request(path):
        button(page, "保存并校验").click()
    release = capture()
    if order == "focus":
        other.bring_to_front()
        page.wait_for_function("!document.hasFocus()")
        page.bring_to_front()
        page.wait_for_function("document.hasFocus()")
    elif order != "stay":
        leave(page)
    release()
    ui.ready(page)
    if order not in ("focus", "stay"):
        reopen(page)
    expect(shop(page)).to_have_value("L-JP")
    actual = read(port, op, "L-JP")
    assert writes == ["L-JP"] and actual["draftVersion"] == before["draftVersion"] + 1
    assert actual["draft"]["title"] == expected
    label = "normalized-" + order
    ok = title(page).input_value() == expected and not page.locator(".composition .pending").count()
    ui.capture(page, label)
    select(page, "L-US")
    expect(title(page)).to_have_value(DRAFTS["L-US"])
    print(label, "已存一版，另一店保稿，标题和保存提示正确", ok, flush=True)
    page.context.close()
    return ok


def conflict(browser, port, op, drafts):
    page = prepare(browser, port, op, "L-JP")
    peer = save_pair(port, op, {"L-JP": drafts["L-JP"]})["L-JP"]
    writes = saves(page)
    path, capture = hold(page, COPIES, 409)
    with page.expect_request(path):
        button(page, "保存并校验").click()
    release = capture()
    leave(page)
    release()
    ui.ready(page)
    reopen(page)
    expect(title(page)).to_have_value(DRAFTS["L-JP"])
    expect(button(page, "使用最新保存稿")).to_be_visible()
    assert writes == ["L-JP"] and read(port, op, "L-JP") == peer
    ui.capture(page, "conflict")
    page.context.close()
    print("conflict 真实改版 409，留本地手改并提示冲突，未覆盖未重发", flush=True)
    return True


def classification(browser, port, op, drafts):
    page = login(browser, port, op, CONTENT)
    select(page, "L-US")
    title(page).fill(drafts["L-US"]["title"])
    for name in ("卖点", "参数", "使用限制"):
        page.get_by_label(name, exact=True).fill("")
    saved = post(page, "保存并校验", "copies")
    assert saved["report"]["blocked"] and not saved["generationBlock"]
    button(page, "换批清单").click()
    spec = page.locator('[data-shop="L-US"] [data-field=spec]')
    expect(spec).to_be_visible()
    action = spec.get_attribute("data-action")
    current = demo.request(port, op, demo.PRODUCT + "cutover")["shops"][0]["rows"][2]
    assert action == current["action"] and not current["text"] and not current["saved"]
    ui.capture(page, "title-only")
    print("title-only 已批准厚度，空参数", action, "现售依据", len(current["current"]), flush=True)
    page.context.close()
    return action == "CHANGE" and bool(current["current"])


def equivalent(browser, port, op, cs):
    page = login(browser, port, op, CONTENT)
    display.enter(page)
    goal, rows = display.samples()
    display.add_goal(page, goal)
    display.record(page, rows[0])
    first = display.record(page, rows[2])
    url = link(page)
    ref = first["items"][0]["observationRef"]
    path = display.PATH + "/observations/" + ref + "?mapping=L-JP"
    original = demo.request(port, cs, path)
    peer = login(browser, port, cs)
    peer.goto(url)
    expect(peer.get_by_test_id("observed-value")).to_have_text(rows[2]["value"])
    display.record(page, rows[1])
    assert demo.request(port, cs, path) == original
    extra = rows[2] | dict(source="日店另一来源", event="supplement", sourceRevision="second", reference="合成归档/二次核对")
    added = display.record(page, extra)
    assert not added["duplicate"] and added["version"] == first["version"] + 2
    with peer.expect_response("**/api/demo/" + path) as resp:
        button(peer, "重新核对").click()
    status = resp.value.status
    if status == 200:
        assert resp.value.json() == original
        expect(peer.get_by_test_id("observed-value")).to_have_text(rows[2]["value"])
    else:
        assert status == 403
        expect(peer.get_by_test_id("observed-value")).to_have_count(0)
    ui.capture(peer, "equivalent")
    latest = added["items"][0]["observationRef"]
    second = display.PATH + "/observations/" + latest + "?mapping=L-JP"
    assert demo.request(port, cs, second)["reference"] == latest
    display.record(page, rows[3])
    for old in (path, second):
        demo.request(port, cs, old, expected=403)
    print("equivalent 较早快照后原链接 200，等价佐证后", status, "回退后两者均拒绝", flush=True)
    peer.context.close()
    page.context.close()
    return status == 200


def exercise(browser, port, settings, project):
    op, cs, west = (settings["WORKBENCH_DEMO_" + user] for user in ("EASTOP", "EASTCS", "WESTOP"))
    tenant = settings["SPRING_FLYWAY_PLACEHOLDERS_EAST"]
    drafts = provision(port, op, cs, west)
    results = [review(browser, port, op, cs, drafts, project, tenant, gain, action)
               for gain in (False, True) for action in ("search", "refresh", "focus")]
    results.extend(denied(browser, port, op, project, tenant, shop_id, action, early)
                   for shop_id in DRAFTS for action in ("READ", "EDIT") for early in (False, True))
    results.append(readonly(browser, port, op, project, tenant))
    results.extend(normalized(browser, port, op, drafts, order) for order in ("leave", "focus", "stay", "plain"))
    results.append(conflict(browser, port, op, drafts))
    results.append(classification(browser, port, op, drafts))
    results.append(equivalent(browser, port, op, cs))
    print("事项权限与原引用通过", sum(results), "/", len(results), flush=True)
    assert all(results)


if __name__ == "__main__":
    main(exercise)
