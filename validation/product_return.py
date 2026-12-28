"""正常协作页面往返。独立窗口转交、退回和认领，接口只读回查，不改授权或拦截响应。"""
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parent))
from product_assignment import read
from product_session import COPIES, DRAFTS, button, demo, expect, inspect, login, main, select, shop, title, ui

SAVED = {"L-US": "Model B cable organizer", "L-JP": "ケーブルホルダー B型"}


def assignment(port, op):
    task = next(t for t in demo.request(port, op)["tasks"] if t["id"] == "US-103")
    return task["owner"], task["revision"]


def change(page, action):
    button(page, "刷新").click()
    ui.ready(page)
    button(page, action).click()
    if action != "认领":
        button(page, "确认" + action).click()
    ui.ready(page)


def start(browser, port, op):
    page = login(browser, port, op)
    ui.open_task(page, "US-103", "goods")
    page.get_by_text("多语言稿件", exact=True).click()
    for mapping, text in SAVED.items():
        select(page, mapping)
        title(page).fill(text)
        with page.expect_response("**/api/demo/" + COPIES) as saved:
            button(page, "保存并校验").click()
        assert saved.value.ok and saved.value.json()["mapping"] == mapping
        ui.ready(page)
        expect(title(page)).to_have_value(text)
    return page


def exercise(browser, port, settings, project):
    op, cs = (settings["WORKBENCH_DEMO_" + user] for user in ("EASTOP", "EASTCS"))
    page = start(browser, port, op)
    before = {m: read(port, op, m) for m in SAVED}
    assert all(before[m]["draftVersion"] == 1 and before[m]["draft"]["title"] == SAVED[m] for m in SAVED)
    # Keep the editor open while other sessions use the regular assignment controls.
    operator = login(browser, port, op, "goods/US-103")
    peer = login(browser, port, cs, "goods/US-103")
    requests = []
    page.on("request", lambda r: requests.append((r.method, r.url.split("/")[-1])) if "/api/demo/" in r.url else None)

    def transfer(reclaim):
        owner, version = assignment(port, op)
        assert owner == "op"
        change(operator, "转交")
        assert assignment(port, op) == ("cs", version + 1)
        if reclaim:
            change(peer, "退回")
            change(operator, "认领")
            assert assignment(port, op) == ("op", version + 3)

    def run(panel, mode):
        for mapping, text in DRAFTS.items():
            select(page, mapping)
            title(page).fill(text)
        expect(shop(page)).to_have_value("L-JP")
        initial = assignment(port, op)
        if mode == "before":
            transfer(True)
        inspect(page, "L-JP", panel)
        if panel == "display" and mode == "steady":
            page.locator(".shops button").filter(has_text="L-US").click()
            expect(page.locator(".shops [aria-pressed=true]")).to_contain_text("L-US")
            ui.ready(page)
        if mode in ("away", "reclaimed", "row-reclaimed", "refresh"):
            transfer(mode != "away")
        target = "L-US" if mode.startswith("row") else "L-JP"
        offset = len(requests)
        if mode == "refresh":
            button(page, "刷新").click()
        elif mode.startswith("row"):
            page.locator('[data-shop="L-US"]').get_by_role("button", name="核对本站稿").click()
        else:
            button(page, "返回文案与交付").click()
        expect(shop(page)).to_be_enabled()
        ui.ready(page)
        selected = shop(page).input_value()
        label = panel + "-" + mode
        ui.capture(page, label)
        reads = [part for _, part in requests[offset:]]
        after = assignment(port, op)
        expected = DRAFTS if after == initial else SAVED
        seen = {}
        for m in SAVED:
            select(page, m)
            seen[m] = title(page).input_value()
            assert title(page).is_editable() == (after[0] == "op")
        assert all(method == "GET" for method, _ in requests)
        for m in SAVED:
            current = read(port, op, m)
            if "assignmentRevision" in before[m]:
                assert current["assignmentRevision"] == after[1]
            assert all(current[k] == before[m][k] for k in ("draft", "draftVersion", "version"))
        good = selected == target and seen == expected
        print(label, "指派版本", initial[1], after[1], "目标/实际", target, selected, "美日手改",
              [seen[m] == DRAFTS[m] for m in SAVED], "返回读取", reads, "通过", good, flush=True)
        if mode == "away":
            change(peer, "退回")
            change(operator, "认领")
            button(page, "刷新").click()
            ui.ready(page)
            for m in SAVED:
                select(page, m)
                expect(title(page)).to_have_value(SAVED[m])
        return good

    checks = [run(panel, mode) for panel in ("list", "display")
              for mode in ("steady", "before", "reclaimed", "away", "refresh")]
    checks += [run("list", mode) for mode in ("row", "row-reclaimed")]
    # The assignment advanced independently. Every other field must still match the original response.
    owner, revision = assignment(port, op)
    assert owner == "op"
    for mapping, initial in before.items():
        expected = initial | {"assignmentRevision": revision} if "assignmentRevision" in initial else initial
        assert read(port, op, mapping) == expected
    print("原窗口仅查询，两店保存稿与版本未变。通过", sum(checks), "/", len(checks), flush=True)
    assert all(checks)


if __name__ == "__main__":
    main(exercise)
