"""同一商品事项内的确认落店和在途保存。使用独立临时库，按两店版本回读。"""
from contextlib import nullcontext
from pathlib import Path
import sys
from uuid import uuid4

sys.path.insert(0, str(Path(__file__).resolve().parent))
from product_scope import hold
from product_session import (CONTENT, COPIES, DRAFTS, button, demo, expect, login, main, prepare,
                             select, shop, switch_away, title, ui, without_shop)
from products import post


def read(port, who, mapping):
    return demo.request(port, who, COPIES + "?mapping=" + mapping)


def save_pair(port, op, drafts):
    result = {}
    for mapping, draft in drafts.items():
        previous = read(port, op, mapping)
        change = dict(requestId=str(uuid4()), operation="SAVE", mapping=mapping, version=previous["version"], draft=draft)
        if "assignmentRevision" in previous:  # --jar also compares earlier builds, which reject unknown fields.
            change["assignmentRevision"] = previous["assignmentRevision"]
        state = demo.request(port, op, COPIES, change)
        assert not state["confirmed"] and state["requiresReview"] and not state["report"]["blocked"]
        result[mapping] = state
    return result


def confirm(browser, port, op, cs, drafts, action, owner, change_scope=None):
    before = save_pair(port, op, drafts)
    page = login(browser, port, op if owner else cs, CONTENT)
    expect(shop(page)).to_have_value("L-US")
    assert title(page).is_editable() == owner
    other = None
    if action == "focus":
        other = switch_away(page)
        page.bring_to_front()
        page.wait_for_function("document.hasFocus()")
        ui.ready(page)
    select(page, "L-JP")
    if change_scope:
        change_scope()
    if action != "direct":
        with page.expect_request("**/api/demo/desk"):
            if action == "search":
                page.keyboard.press("Control+k")
                expect(page.locator("dialog[open]")).to_be_visible()
                page.keyboard.press("Escape")
            elif action == "refresh":
                button(page, "刷新").click()
            else:
                other.bring_to_front()
                page.wait_for_function("!document.hasFocus()")
                page.bring_to_front()
                page.wait_for_function("document.hasFocus()")
        ui.ready(page)
    expect(shop(page)).to_be_enabled()
    selected = shop(page).input_value()
    label = ("owner-" if owner else "reviewer-") + action
    if change_scope:
        materials = next(t for t in demo.request(port, cs)["tasks"] if t["id"] == "US-103")["canReadMaterials"]
        label += "-gain" if materials else "-loss"
        assert all(read(port, cs, m)["canConfirm"] for m in DRAFTS)
        assert bool(page.get_by_text("换批清单", exact=True).count()) == materials
    writes = []
    page.on("request", lambda r: writes.append(r.post_data_json["mapping"]) if
            r.method == "POST" and r.url.endswith(COPIES) else None)
    button(page, "复核此版").click()
    dialog = page.get_by_role("dialog", name="复核稿件版本")
    expect(dialog).to_contain_text(before[selected]["draft"]["title"])
    expect(dialog).to_contain_text("v" + str(before[selected]["draftVersion"]))
    ui.capture(page, label)
    result = post(page, "确认此版", "copies")
    assert writes == [selected] and result["mapping"] == selected and result["confirmed"]
    # Another identity reads both shops. Never infer the actual target from the dialog or POST alone.
    after = {m: read(port, cs if owner else op, m) for m in DRAFTS}
    confirmed = [m for m, state in after.items() if state["confirmed"]]
    for m, state in after.items():
        assert state["draftVersion"] == before[m]["draftVersion"] and state["draft"] == drafts[m]
        assert state["version"] == before[m]["version"] + int(m == selected)
    print(label, "原选 L-JP 弹窗", selected, "提交", writes, "另一身份回读已确认", confirmed, flush=True)
    page.context.close()
    return selected == "L-JP" and confirmed == ["L-JP"]


def saving(browser, port, op, project, tenant, lost, order):
    kept = next(m for m in DRAFTS if m != lost)
    label = "save-" + lost + "-" + order
    page = prepare(browser, port, op, kept)
    new_title = DRAFTS[kept] + " " + order
    title(page).fill(new_title)
    before = {m: read(port, op, m) for m in DRAFTS}
    path, capture = hold(page, COPIES)
    replies = []
    writes = []
    page.on("request", lambda r: writes.append(r.post_data_json["mapping"]) if
            r.method == "POST" and r.url.endswith(COPIES) else None)

    def leave():
        page.get_by_role("link", name="返回原事项", exact=True).click()
        expect(page.get_by_text("多语言稿件", exact=True)).to_be_visible()

    def reopen():
        page.get_by_text("多语言稿件", exact=True).click()
        expect(shop(page)).to_be_enabled()
        ui.ready(page)

    with without_shop(project, tenant, lost) if order != "allowed" else nullcontext():
        with page.expect_request(path):
            button(page, "保存并校验").click()
        deliver = capture(replies.append)
        visible = [item["mapping"] for item in replies[0]["listings"]]
        assert set(visible) == (set(DRAFTS) if order == "allowed" else {kept})
        if order == "stay":
            deliver()
            expect(page.get_by_text("已保存并校验", exact=False)).to_be_visible()
            leave()
        else:
            leave()
            if order != "early":
                deliver()
                ui.ready(page)
        if order == "back":
            reopen()
            expect(shop(page).locator("option")).to_have_count(1)
    if order == "early":
        deliver()
        ui.ready(page)
    if order == "back":
        button(page, "刷新").click()
    else:
        reopen()
    expect(shop(page).locator("option")).to_have_count(2)
    select(page, kept)
    expect(title(page)).to_have_value(new_title)
    select(page, lost)
    actual = title(page).input_value()
    ui.capture(page, label)
    assert writes == [kept] and read(port, op, lost) == before[lost]
    state = read(port, op, kept)
    assert state["draftVersion"] == before[kept]["draftVersion"] + 1 and state["draft"]["title"] == new_title
    print(label, "保存", writes, "响应目录", visible, "另一店手改仍在", actual == DRAFTS[lost],
          "另一店服务端未变", flush=True)
    page.context.close()
    return actual == (DRAFTS[lost] if order == "allowed" else before[lost]["draft"]["title"])


def provision(port, op, cs, west):
    demo.verify_imports(port, op, cs, west)
    ledger, old = demo.verify_reviews(port, op, cs, west)
    demo.request(port, op, demo.PRODUCT + "decisions", demo.approval(ledger, old, 0, "L-JP"))
    demo.request(port, op, demo.PRODUCT + "supply", demo.window(old, 0, "L-JP", demo.BEGIN))
    drafts = {}
    for mapping in DRAFTS:
        change = dict(requestId=str(uuid4()), operation="GENERATE", mapping=mapping, version=0)
        drafts[mapping] = demo.request(port, op, COPIES, change)["runs"][0]["draft"]
    # Distinct versions make a switch to another shop observable even with similar copy.
    save_pair(port, op, {"L-US": drafts["L-US"]})
    return drafts


def exercise(browser, port, settings, project):
    op, cs, west = (settings["WORKBENCH_DEMO_" + user] for user in ("EASTOP", "EASTCS", "WESTOP"))
    tenant = settings["SPRING_FLYWAY_PLACEHOLDERS_EAST"]
    drafts = provision(port, op, cs, west)
    checks = [confirm(browser, port, op, cs, drafts, action, owner)
              for owner in (False, True) for action in ("direct", "search", "refresh", "focus")]
    checks += [saving(browser, port, op, project, tenant, lost, order)
               for lost in DRAFTS for order in ("leave", "early", "stay", "back", "allowed")]
    print("事项授权及实际落店通过", sum(checks), "/", len(checks), flush=True)
    assert all(checks)


if __name__ == "__main__":
    main(exercise)
